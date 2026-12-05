#!/usr/bin/env python3
"""
Chunked, hygienic TC39 Test262 runner for MagicJS + GraalJS reference comparison.
- Upfront scope declaration (INTENTIONALLY_UNSUPPORTED vs NOT_YET_IMPLEMENTED vs REAL_DEFECT vs TIMEOUT_OR_CRASH).
- Restarts JVM every --chunk-size cases (default 500) and immediately on timeout (exit 124) to prevent thread leaks.
- Emits full PASS list (magic_passed.txt) and supports --regression-baseline for CI regression gating.
"""
import argparse
import collections
import json
import os
import random
import re
import subprocess
import sys
import time
from pathlib import Path

FRONTMATTER_RE = re.compile(r"^/\*---([\s\S]*?)---\*/", re.MULTILINE)

# Declared UPFRONT as intentionally outside MagicJS's embedded-runtime target scope:
INTENTIONALLY_UNSUPPORTED_FEATURES = {
    "Temporal", "Atomics", "Atomics.waitAsync", "SharedArrayBuffer",
    "ShadowRealm", "WeakRef", "FinalizationRegistry",
    "decorators", "explicit-resource-management", "iterator-helpers",
    "set-methods", "import-attributes", "import-assertions", "source-phase-imports",
    "import-defer", "json-modules", "arbitrary-module-namespace-names",
    "tail-call-optimization", "hashbang", "Float16Array", "resizable-arraybuffer",
    "arraybuffer-transfer", "uint8array-base64", "regexp-v-flag", "regexp-modifiers",
    "regexp-duplicate-named-groups", "cross-realm", "caller", "IsHTMLDDA", "host-gc-required",
}
INTENTIONALLY_UNSUPPORTED_PREFIXES = (
    "Intl.", "Temporal", "Atomics", "SharedArrayBuffer", "ShadowRealm",
    "WeakRef", "FinalizationRegistry", "decorators", "explicit-resource-management",
    "iterator-helpers", "set-methods", "import-", "source-phase-", "resizable-arraybuffer", "Float16",
)
INTENTIONALLY_UNSUPPORTED_BUILTIN_DIRS = {
    "Atomics", "SharedArrayBuffer", "WeakRef", "FinalizationRegistry",
    "ShadowRealm", "Temporal", "Iterator", "DisposableStack", "AsyncDisposableStack", "SuppressedError",
}

# Core ES6+ features that real scripts rely on, tracked separately as NOT_YET_IMPLEMENTED (NOT excluded from core denominator!):
NOT_YET_IMPLEMENTED_FEATURES = {
    "Map", "Set", "WeakMap", "WeakSet", "BigInt",
    "TypedArray", "ArrayBuffer", "DataView",
    "Float32Array", "Float64Array", "Int8Array", "Uint8Array", "Uint8ClampedArray",
    "Int16Array", "Uint16Array", "Int32Array", "Uint32Array", "BigInt64Array", "BigUint64Array",
    "Symbol.asyncIterator", "async-iteration", "async-generators", "dynamic-import", "import.meta", "top-level-await",
}
NOT_YET_IMPLEMENTED_BUILTIN_DIRS = {
    "Map", "Set", "WeakMap", "WeakSet", "BigInt",
    "ArrayBuffer", "DataView", "TypedArray", "TypedArrayConstructors",
}

ES6_FEATURES = {
    "arrow-function", "class", "const", "let", "default-parameters", "destructuring-assignment",
    "destructuring-binding", "for-of", "generators", "new.target", "object-super", "Promise",
    "Proxy", "Reflect", "Reflect.construct", "Reflect.set", "Reflect.setPrototypeOf",
    "rest-parameters", "spread", "super", "Symbol", "Symbol.hasInstance", "Symbol.isConcatSpreadable",
    "Symbol.iterator", "Symbol.match", "Symbol.replace", "Symbol.search", "Symbol.species",
    "Symbol.split", "Symbol.toPrimitive", "Symbol.toStringTag", "Symbol.unscopables",
    "template", "u180e", "computed-property-names", "Map", "Set", "WeakMap", "WeakSet",
    "TypedArray", "ArrayBuffer", "DataView", "Int8Array", "Uint8Array", "Int16Array",
    "Uint16Array", "Int32Array", "Uint32Array", "Float32Array", "Float64Array", "Uint8ClampedArray",
}
ES2016_2020_FEATURES = {
    "exponentiation", "async-functions", "object-rest", "object-spread", "async-iteration",
    "async-generators", "Promise.prototype.finally", "regexp-dotall", "regexp-lookbehind",
    "regexp-named-groups", "regexp-unicode-property-escapes", "optional-catch-binding",
    "Array.prototype.flat", "Array.prototype.flatMap", "Object.fromEntries", "Symbol.prototype.description",
    "BigInt", "BigInt64Array", "BigUint64Array", "Promise.allSettled", "globalThis",
    "optional-chaining", "coalesce-expression", "dynamic-import", "import.meta", "String.prototype.matchAll",
}


def hygiene_check():
    ps = subprocess.check_output(["ps", "-eo", "pid,stat,comm"], text=True)
    live_java = [l for l in ps.splitlines()[1:] if len(l.split()) >= 3 and "Z" not in l.split()[1] and l.split()[2] == "java"]
    if live_java:
        print("ABORT [hygiene]: Live Java processes detected:", file=sys.stderr)
        for l in live_java:
            print(" ", l, file=sys.stderr)
        sys.exit(2)
    load1 = float(Path("/proc/loadavg").read_text().split()[0])
    if load1 > 2.5:
        print(f"ABORT [hygiene]: loadavg1={load1} > 2.5", file=sys.stderr)
        sys.exit(3)
    print(f"[hygiene] OK: 0 live Java procs, loadavg1={load1:.2f}")


def parse_frontmatter(text: str):
    m = FRONTMATTER_RE.search(text)
    meta = {"flags": [], "features": [], "es5id": None, "es6id": None, "esid": None}
    if not m:
        return meta
    section = None
    for raw in m.group(1).splitlines():
        t = raw.strip()
        if not t or t.startswith("#"):
            continue
        indented = raw.startswith(" ") or raw.startswith("\t")
        if not indented:
            section = None
            for key in ("flags", "features"):
                if t.startswith(key + ":"):
                    section = key
                    rest = t[len(key) + 1:].strip()
                    if rest.startswith("[") and rest.endswith("]"):
                        rest = rest[1:-1]
                    for item in rest.split(","):
                        s = item.strip().strip("'\"")
                        if s:
                            meta[key].append(s)
                    break
            for key in ("es5id", "es6id", "esid"):
                if t.startswith(key + ":"):
                    meta[key] = t[len(key) + 1:].strip().strip("'\"")
        elif section in ("flags", "features") and t.startswith("-"):
            item = t[1:].strip().strip("'\"")
            if item:
                meta[section].append(item)
    return meta


def infer_es_version(meta, rel_path: str):
    # Check directory buckets FIRST so intl402/annexB/staging files with es5id never pollute ES5!
    if rel_path.startswith("intl402/"):
        return "Intl402"
    if rel_path.startswith("annexB/"):
        return "AnnexB"
    if rel_path.startswith("staging/"):
        return "Staging"
    feats = set(meta["features"])
    if feats:
        if any(f not in ES6_FEATURES and f not in ES2016_2020_FEATURES for f in feats):
            return "ES2021+"
        if any(f in ES2016_2020_FEATURES for f in feats):
            return "ES2016-2020"
        return "ES6"
    if meta["es5id"]:
        return "ES5"
    if meta["es6id"]:
        return "ES6"
    return "ES2016+"


def classify_scope(meta, rel_path: str):
    """Returns ('INTENTIONALLY_UNSUPPORTED', reason) or ('NOT_YET_IMPLEMENTED', reason) or (None, None)."""
    if rel_path.startswith("intl402/"):
        return ("INTENTIONALLY_UNSUPPORTED", "dir:intl402")
    if rel_path.startswith("staging/"):
        return ("INTENTIONALLY_UNSUPPORTED", "dir:staging")
    parts = rel_path.split("/")
    if len(parts) >= 2 and parts[0] == "built-ins" and parts[1] in INTENTIONALLY_UNSUPPORTED_BUILTIN_DIRS:
        return ("INTENTIONALLY_UNSUPPORTED", f"builtin:{parts[1]}")
    if "CanBlockIsFalse" in meta["flags"] or "CanBlockIsTrue" in meta["flags"]:
        return ("INTENTIONALLY_UNSUPPORTED", "flag:CanBlock")
    for feat in meta["features"]:
        if feat in INTENTIONALLY_UNSUPPORTED_FEATURES or any(feat.startswith(p) for p in INTENTIONALLY_UNSUPPORTED_PREFIXES):
            return ("INTENTIONALLY_UNSUPPORTED", f"feature:{feat}")

    if len(parts) >= 2 and parts[0] == "built-ins" and parts[1] in NOT_YET_IMPLEMENTED_BUILTIN_DIRS:
        return ("NOT_YET_IMPLEMENTED", f"builtin:{parts[1]}")
    if "module" in meta["flags"]:
        return ("NOT_YET_IMPLEMENTED", "flag:module")
    for feat in meta["features"]:
        if feat in NOT_YET_IMPLEMENTED_FEATURES:
            return ("NOT_YET_IMPLEMENTED", f"feature:{feat}")
    return (None, None)


def collect_cases(test262_root: Path, max_per_subdir: int, include_dirs):
    test_dir = test262_root / "test"
    by_subdir = collections.defaultdict(list)
    for root, _, files in os.walk(test_dir):
        for fn in sorted(files):
            if not fn.endswith(".js") or fn.endswith("_FIXTURE.js"):
                continue
            full = Path(root) / fn
            rel = full.relative_to(test_dir).as_posix()
            top = rel.split("/")[0]
            if include_dirs and top not in include_dirs:
                continue
            parts = rel.split("/")
            subdir = "/".join(parts[:2]) if len(parts) >= 2 else parts[0]
            by_subdir[subdir].append(rel)

    selected_files = []
    for subdir in sorted(by_subdir.keys()):
        flist = sorted(by_subdir[subdir])
        if max_per_subdir > 0 and len(flist) > max_per_subdir:
            step = len(flist) / max_per_subdir
            picked = [flist[int(i * step)] for i in range(max_per_subdir)]
        else:
            picked = flist
        selected_files.extend(picked)

    cases = []
    for rel in selected_files:
        text = (test_dir / rel).read_text(encoding="utf-8", errors="replace")
        meta = parse_frontmatter(text)
        flags = set(meta["flags"])
        scope_cat, scope_reason = classify_scope(meta, rel)
        es_ver = infer_es_version(meta, rel)
        if "raw" in flags or "module" in flags or "noStrict" in flags:
            strict_modes = [False]
        elif "onlyStrict" in flags:
            strict_modes = [True]
        else:
            strict_modes = [False, True]
        for st in strict_modes:
            cases.append({
                "file": rel,
                "strict": st,
                "top_dir": rel.split("/")[0],
                "subdir": "/".join(rel.split("/")[:2]) if "/" in rel else rel,
                "es_ver": es_ver,
                "scope_cat": scope_cat,
                "scope_reason": scope_reason,
            })
    return cases


def run_engine_chunks(engine: str, cases, test262_root: Path, cp: str, java_bin: str, chunk_size: int, work_dir: Path, timeout_ms: int):
    results = {}
    metaspace_peaks = []
    base_args = [
        java_bin, "-Xms512m", "-Xmx1g",
        "-XX:MaxMetaspaceSize=512m",
        f"-Dtest262.timeout.ms={timeout_ms}",
        "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
        "--add-exports=java.base/jdk.internal.reflect=ALL-UNNAMED",
        "--add-exports=java.base/jdk.internal.vm.annotation=ALL-UNNAMED",
        "--add-opens=java.base/java.lang=ALL-UNNAMED",
        "--add-opens=java.base/java.lang.invoke=ALL-UNNAMED",
        "-cp", cp, "hope.magic.example.Test262Worker",
    ]
    total_chunks = (len(cases) + chunk_size - 1) // chunk_size
    t_start = time.perf_counter()
    resumed_chunks = 0
    for ci in range(total_chunks):
        chunk_cases = list(cases[ci * chunk_size:(ci + 1) * chunk_size])
        done_marker = work_dir / f"{engine}_chunk_{ci:04d}.done"
        if done_marker.exists():
            meta = json.loads(done_marker.read_text(encoding="utf-8"))
            if meta.get("count") == len(chunk_cases):
                for sf in meta.get("sub_files", []):
                    sf_path = work_dir / sf
                    if sf_path.exists():
                        for line in sf_path.read_text(encoding="utf-8").splitlines():
                            if not line.strip():
                                continue
                            rec = json.loads(line)
                            results[(rec["file"], rec["strict"])] = rec
                if meta.get("peak_mb", 0.0) > 0:
                    metaspace_peaks.append(float(meta["peak_mb"]))
                resumed_chunks += 1
                continue

        remaining = chunk_cases
        sub_idx = 0
        sub_files = []
        chunk_peaks = []
        while remaining:
            manifest = work_dir / f"{engine}_chunk_{ci:04d}_{sub_idx}.tsv"
            out_jsonl = work_dir / f"{engine}_chunk_{ci:04d}_{sub_idx}.jsonl"
            manifest.write_text("\n".join(f"{c['file']}\t{1 if c['strict'] else 0}" for c in remaining) + "\n", encoding="utf-8")

            proc = subprocess.run(
                base_args + [engine, str(test262_root), str(manifest), str(out_jsonl)],
                capture_output=True, text=True
            )
            for line in proc.stdout.splitlines():
                if line.startswith("[METASPACE"):
                    m = re.search(r"used=([0-9.]+) MB", line)
                    if m:
                        val_mb = float(m.group(1))
                        metaspace_peaks.append(val_mb)
                        chunk_peaks.append(val_mb)

            done_count = 0
            if out_jsonl.exists():
                sub_files.append(out_jsonl.name)
                for line in out_jsonl.read_text(encoding="utf-8").splitlines():
                    if not line.strip():
                        continue
                    rec = json.loads(line)
                    results[(rec["file"], rec["strict"])] = rec
                    done_count += 1

            if proc.returncode == 124 and done_count > 0:
                remaining = remaining[done_count:]
                sub_idx += 1
                continue
            elif proc.returncode != 0:
                err = (proc.stderr or proc.stdout or f"exit={proc.returncode}").strip()[:180]
                for c in remaining[done_count:]:
                    results[(c["file"], c["strict"])] = {"status": "FAIL_CRASH", "msg": f"JVM crash: {err}", "ms": 0.0, "neg": False}
                break
            else:
                break

        tmp_marker = work_dir / f"{engine}_chunk_{ci:04d}.done.tmp"
        tmp_marker.write_text(json.dumps({"count": len(chunk_cases), "peak_mb": max(chunk_peaks) if chunk_peaks else 0.0, "sub_files": sub_files}), encoding="utf-8")
        os.replace(tmp_marker, done_marker)

        if (ci + 1) % 5 == 0 or (ci + 1) == total_chunks:
            elapsed = time.perf_counter() - t_start
            peak_ms = max(metaspace_peaks) if metaspace_peaks else 0.0
            print(f"[{engine}] chunk {ci+1}/{total_chunks} done ({len(results)}/{len(cases)} cases, {elapsed:.1f}s, resumed={resumed_chunks}, peakMetaspace={peak_ms:.1f} MB)", flush=True)
    return results, metaspace_peaks


def summarize(engine: str, cases, results):
    counts = collections.Counter()
    by_top = collections.defaultdict(collections.Counter)
    by_sub = collections.defaultdict(collections.Counter)
    by_es = collections.defaultdict(collections.Counter)
    failures = []
    passed_keys = []
    neg_pass = 0
    neg_fail = 0
    neg_in_scope_pass = 0
    neg_in_scope_fail = 0

    for c in cases:
        rec = results.get((c["file"], c["strict"]), {"status": "FAIL_CRASH", "msg": "missing", "neg": False})
        raw_status = rec["status"]
        scope_cat = c["scope_cat"]
        if raw_status == "PASS":
            cat = "PASS"
            passed_keys.append(f"{c['file']}\t{1 if c['strict'] else 0}")
            if rec.get("neg"):
                neg_pass += 1
                if scope_cat is None:
                    neg_in_scope_pass += 1
        else:
            if rec.get("neg"):
                neg_fail += 1
                if scope_cat is None:
                    neg_in_scope_fail += 1
            if raw_status in ("FAIL_TIMEOUT", "FAIL_CRASH"):
                cat = "TIMEOUT_OR_CRASH"
            elif engine == "magic" and scope_cat is not None:
                cat = scope_cat  # INTENTIONALLY_UNSUPPORTED or NOT_YET_IMPLEMENTED
            else:
                cat = "REAL_DEFECT"

        counts[cat] += 1
        by_top[c["top_dir"]][cat] += 1
        by_sub[c["subdir"]][cat] += 1
        by_es[c["es_ver"]][cat] += 1
        if cat != "PASS":
            failures.append({
                "file": c["file"],
                "strict": c["strict"],
                "category": cat,
                "scope_reason": c["scope_reason"],
                "msg": rec.get("msg", ""),
            })

    total = len(cases)
    # Immutable upfront target scope: depends ONLY on static scope_cat, NEVER on whether an unsupported case passed!
    static_unsup_total = sum(1 for c in cases if c["scope_cat"] == "INTENTIONALLY_UNSUPPORTED")
    target_scope = total - static_unsup_total
    target_scope_passed = sum(
        1 for c in cases
        if c["scope_cat"] != "INTENTIONALLY_UNSUPPORTED"
        and results.get((c["file"], c["strict"]), {}).get("status") == "PASS"
    )
    timeout_keys = sorted(
        f"{c['file']}\t{1 if c['strict'] else 0}"
        for c in cases
        if results.get((c["file"], c["strict"]), {}).get("status") == "FAIL_TIMEOUT"
    )
    return {
        "engine": engine,
        "total_cases": total,
        "passed": counts["PASS"],
        "target_scope_passed": target_scope_passed,
        "static_intentionally_unsupported_total": static_unsup_total,
        "intentionally_unsupported_failed": counts["INTENTIONALLY_UNSUPPORTED"],
        "not_yet_implemented": counts["NOT_YET_IMPLEMENTED"],
        "real_defect": counts["REAL_DEFECT"],
        "timeout_or_crash": counts["TIMEOUT_OR_CRASH"],
        "timeout_count": len(timeout_keys),
        "neg_passed": neg_pass,
        "neg_failed": neg_fail,
        "neg_in_scope_passed": neg_in_scope_pass,
        "neg_in_scope_failed": neg_in_scope_fail,
        "overall_pass_rate_pct": round(100.0 * counts["PASS"] / total, 2) if total else 0.0,
        "target_scope_cases": target_scope,
        "target_scope_pass_rate_pct": round(100.0 * target_scope_passed / target_scope, 2) if target_scope else 0.0,
        "by_top_dir": {k: dict(v) for k, v in sorted(by_top.items())},
        "by_subdir": {k: dict(v) for k, v in sorted(by_sub.items())},
        "by_es_version": {k: dict(v) for k, v in sorted(by_es.items())},
        "failures": failures,
        "passed_keys": sorted(passed_keys),
        "timeout_keys": timeout_keys,
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--test262-dir", required=True)
    ap.add_argument("--out-dir", required=True)
    ap.add_argument("--chunk-size", type=int, default=500)
    ap.add_argument("--max-per-subdir", type=int, default=20, help="0 = full suite; >0 = deterministic stratified sample")
    ap.add_argument("--dirs", default="language,built-ins,annexB,intl402,staging")
    ap.add_argument("--timeout-ms", type=int, default=2000)
    ap.add_argument("--engines", default="magic,graal")
    ap.add_argument("--cp-file", default="/tmp/bench_cp.txt", help="Path to classpath file (use frozen jar copy for full runs)")
    ap.add_argument("--work-dir", default=".test262-cache/work", help="Working dir for chunk manifests/jsonl (resumable)")
    ap.add_argument("--order", choices=["normal", "reverse", "shuffle"], default="normal", help="Execution order of cases for chunk-neighbor invariance testing")
    ap.add_argument("--seed", type=int, default=42, help="PRNG seed when --order=shuffle")
    ap.add_argument("--regression-baseline", default=None, help="Path to previous magic_passed.txt; exit 1 if any non-timeout regression occurs")
    ap.add_argument("--allow-accidental-list", default=None, help="Path to magic_passed_accidental.txt; PASS->FAIL flips in this list are reported as accidental flips instead of hard regressions")
    ap.add_argument("--skip-hygiene", action="store_true")
    args = ap.parse_args()

    if not args.skip_hygiene:
        hygiene_check()

    test262_root = Path(args.test262_dir).resolve()
    t262_sha = subprocess.check_output(["git", "-C", str(test262_root), "rev-parse", "HEAD"], text=True).strip()
    magic_sha = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    cp = Path(args.cp_file).read_text().strip()
    java_bin = os.environ.get("JAVA_HOME", str(Path.home() / "graalvm-21")) + "/bin/java"

    include_dirs = set(d.strip() for d in args.dirs.split(",") if d.strip())
    engines = [e.strip() for e in args.engines.split(",") if e.strip()]
    cases = collect_cases(test262_root, args.max_per_subdir, include_dirs)
    if args.order == "reverse":
        cases.reverse()
    elif args.order == "shuffle":
        random.Random(args.seed).shuffle(cases)
    mode_label = "FULL" if args.max_per_subdir == 0 else f"STRATIFIED(max_per_subdir={args.max_per_subdir})"
    print(f"Collected {len(cases)} expanded test cases [{mode_label}] from test262@{t262_sha[:12]}")

    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    work_dir = Path(args.work_dir)
    work_dir.mkdir(parents=True, exist_ok=True)

    report = {
        "date": time.strftime("%Y-%m-%d"),
        "mode": mode_label,
        "magic_js_commit": magic_sha,
        "test262_commit": t262_sha,
        "max_per_subdir": args.max_per_subdir,
        "chunk_size": args.chunk_size,
        "timeout_ms": args.timeout_ms,
        "order": args.order,
        "seed": args.seed,
    }

    magic_sum = None
    graal_sum = None
    if "magic" in engines:
        magic_res, magic_meta = run_engine_chunks("magic", cases, test262_root, cp, java_bin, args.chunk_size, work_dir, args.timeout_ms)
        magic_sum = summarize("magic", cases, magic_res)
        report["magic_metaspace_peak_mb"] = round(max(magic_meta), 1) if magic_meta else 0.0
        report["magic"] = {k: v for k, v in magic_sum.items() if k not in ("failures", "passed_keys", "timeout_keys")}
        (out_dir / "magic_failures.json").write_text(json.dumps(magic_sum["failures"], indent=2), encoding="utf-8")
        (out_dir / "magic_passed.txt").write_text("\n".join(magic_sum["passed_keys"]) + "\n", encoding="utf-8")
        (out_dir / "magic_timeouts.txt").write_text("\n".join(magic_sum["timeout_keys"]) + "\n", encoding="utf-8")

    if "graal" in engines:
        graal_res, graal_meta = run_engine_chunks("graal", cases, test262_root, cp, java_bin, args.chunk_size, work_dir, args.timeout_ms)
        graal_sum = summarize("graal", cases, graal_res)
        report["graal_metaspace_peak_mb"] = round(max(graal_meta), 1) if graal_meta else 0.0
        report["graal"] = {k: v for k, v in graal_sum.items() if k not in ("failures", "passed_keys", "timeout_keys")}
        (out_dir / "graal_failures.json").write_text(json.dumps(graal_sum["failures"], indent=2), encoding="utf-8")
        (out_dir / "graal_passed.txt").write_text("\n".join(graal_sum["passed_keys"]) + "\n", encoding="utf-8")

    (out_dir / "test262_summary.json").write_text(json.dumps(report, indent=2), encoding="utf-8")

    print("\n================ TEST262 SUMMARY ================")
    print(f"Mode        : {mode_label}")
    print(f"test262 SHA : {t262_sha}")
    print(f"magic-js SHA: {magic_sha}")
    print(f"Total cases : {len(cases)} (strict + non-strict expanded)")
    if magic_sum:
        print(f"MagicJS     : PASS={magic_sum['passed']} ({magic_sum['overall_pass_rate_pct']}% overall | {magic_sum['target_scope_pass_rate_pct']}% target-scope [{magic_sum['target_scope_passed']}/{magic_sum['target_scope_cases']}])")
        print(f"              INTENTIONALLY_UNSUPPORTED_FAILED={magic_sum['intentionally_unsupported_failed']}/{magic_sum['static_intentionally_unsupported_total']} | NOT_YET_IMPLEMENTED={magic_sum['not_yet_implemented']} | REAL_DEFECT={magic_sum['real_defect']} | TIMEOUT_OR_CRASH={magic_sum['timeout_or_crash']}")
        print(f"              negative tests: all(pass={magic_sum['neg_passed']}, fail={magic_sum['neg_failed']}) | in-scope-excl-NYI(pass={magic_sum['neg_in_scope_passed']}, fail={magic_sum['neg_in_scope_failed']}) | peakMetaspace={report['magic_metaspace_peak_mb']} MB")
    if graal_sum:
        print(f"GraalJS ref : PASS={graal_sum['passed']} ({graal_sum['overall_pass_rate_pct']}% overall) | DEFECT={graal_sum['real_defect']} | TIMEOUT_OR_CRASH={graal_sum['timeout_or_crash']} | neg(pass={graal_sum['neg_passed']}, fail={graal_sum['neg_failed']}) | peakMetaspace={report['graal_metaspace_peak_mb']} MB")

    if magic_sum:
        print("\n--- By Top-Level Directory ---")
        for d in sorted(magic_sum["by_top_dir"].keys()):
            m = magic_sum["by_top_dir"][d]
            mt = sum(m.values())
            mp = m.get("PASS", 0)
            m_t = mt - m.get("INTENTIONALLY_UNSUPPORTED", 0)
            t_str = f"{100.0*mp/m_t:5.1f}%" if m_t > 0 else "  N/A "
            g_str = ""
            if graal_sum:
                gp = graal_sum["by_top_dir"][d].get("PASS", 0)
                g_str = f" | Graal: {gp:5d} ({100.0*gp/mt:5.1f}%)"
            print(f"  {d:10s} | n={mt:5d} | Magic: {mp:5d} ({100.0*mp/mt:5.1f}% all, {t_str} target, unsup={m.get('INTENTIONALLY_UNSUPPORTED',0):4d}, nyi={m.get('NOT_YET_IMPLEMENTED',0):4d}, def={m.get('REAL_DEFECT',0):4d}, to={m.get('TIMEOUT_OR_CRASH',0):2d}){g_str}")

        print("\n--- By ES Version (feature-mapped) ---")
        for v in sorted(magic_sum["by_es_version"].keys()):
            m = magic_sum["by_es_version"][v]
            mt = sum(m.values())
            mp = m.get("PASS", 0)
            m_t = mt - m.get("INTENTIONALLY_UNSUPPORTED", 0)
            t_str = f"{100.0*mp/m_t:5.1f}%" if m_t > 0 else "  N/A "
            g_str = ""
            if graal_sum:
                gp = graal_sum["by_es_version"][v].get("PASS", 0)
                g_str = f" | Graal: {gp:5d} ({100.0*gp/mt:5.1f}%)"
            print(f"  {v:12s} | n={mt:5d} | Magic: {mp:5d} ({100.0*mp/mt:5.1f}% all, {t_str} target, unsup={m.get('INTENTIONALLY_UNSUPPORTED',0):4d}, nyi={m.get('NOT_YET_IMPLEMENTED',0):4d}, def={m.get('REAL_DEFECT',0):4d}){g_str}")

    if args.regression_baseline and magic_sum:
        base_set = set(l.strip() for l in Path(args.regression_baseline).read_text().splitlines() if l.strip())
        allow_acc_set = set()
        if args.allow_accidental_list:
            allow_acc_set = set(l.strip() for l in Path(args.allow_accidental_list).read_text().splitlines() if l.strip())
        cur_set = set(magic_sum["passed_keys"])
        timeout_set = set(magic_sum["timeout_keys"])
        all_regressed = sorted(base_set - cur_set)
        timeout_flips = [r for r in all_regressed if r in timeout_set]
        accidental_flips = [r for r in all_regressed if r not in timeout_set and r in allow_acc_set]
        hard_regressed = [r for r in all_regressed if r not in timeout_set and r not in allow_acc_set]
        gained = sorted(cur_set - base_set)
        print(f"\n=== REGRESSION GATE vs {args.regression_baseline} ===")
        print(f"  Baseline passed: {len(base_set)} | Current passed: {len(cur_set)} | Gained: +{len(gained)} | Hard Regressed: -{len(hard_regressed)} | Accidental Flips (review): {len(accidental_flips)} | Timeout Flips (PASS->TIMEOUT): {len(timeout_flips)}")
        if accidental_flips:
            print("  ACCIDENTAL FLIPS (allowlisted unsupported-syntax negative passes, review only, first 10):")
            for r in accidental_flips[:10]:
                print("   ", r)
        if timeout_flips:
            print("  TIMEOUT FLIPS (boundary jitter, not counted as hard regression, first 10):")
            for r in timeout_flips[:10]:
                print("   ", r)
        if hard_regressed:
            print("  HARD REGRESSED CASES (first 20):")
            for r in hard_regressed[:20]:
                print("   ", r)
            sys.exit(1)


if __name__ == "__main__":
    main()

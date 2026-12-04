#!/usr/bin/env python3
"""
Chunked, hygienic TC39 Test262 runner for MagicJS + GraalJS reference comparison.
Restarts JVM every --chunk-size cases (default 500) to bound Metaspace and logs peak Metaspace.
"""
import argparse
import collections
import json
import os
import re
import subprocess
import sys
import time
from pathlib import Path

FRONTMATTER_RE = re.compile(r"^/\*---([\s\S]*?)---\*/", re.MULTILINE)

# Features explicitly outside MagicJS's implemented built-in/runtime scope
# (verified via runtime typeof checks on JSContext globals).
UNSUPPORTED_FEATURES = {
    "Temporal", "Atomics", "Atomics.waitAsync", "SharedArrayBuffer",
    "BigInt", "TypedArray", "ArrayBuffer", "DataView", "Float16Array",
    "Float32Array", "Float64Array", "Int8Array", "Uint8Array", "Uint8ClampedArray",
    "Int16Array", "Uint16Array", "Int32Array", "Uint32Array", "BigInt64Array", "BigUint64Array",
    "resizable-arraybuffer", "arraybuffer-transfer", "uint8array-base64",
    "Map", "Set", "WeakMap", "WeakSet", "WeakRef", "FinalizationRegistry",
    "ShadowRealm", "decorators", "explicit-resource-management", "iterator-helpers",
    "set-methods", "import-attributes", "import-assertions", "source-phase-imports",
    "import-defer", "dynamic-import", "import.meta", "top-level-await",
    "regexp-v-flag", "regexp-modifiers", "regexp-duplicate-named-groups",
    "tail-call-optimization", "hashbang", "json-modules", "arbitrary-module-namespace-names",
    "Symbol.asyncIterator", "async-iteration", "async-generators",
    "Intl.DateTimeFormat-extend-timezonename", "Intl.DisplayNames", "Intl.DurationFormat",
    "Intl.ListFormat", "Intl.Locale", "Intl.NumberFormat-v3", "Intl.RelativeTimeFormat",
    "Intl.Segmenter", "Intl-enumeration", "Intl.Locale-info",
    "cross-realm", "caller", "IsHTMLDDA", "host-gc-required",
}

UNSUPPORTED_FEATURE_PREFIXES = (
    "Intl.", "Temporal", "Atomics", "SharedArrayBuffer", "TypedArray",
    "Float16", "BigInt", "ShadowRealm", "WeakRef", "FinalizationRegistry",
    "decorators", "explicit-resource-management", "iterator-helpers",
    "set-methods", "import-", "source-phase-", "resizable-arraybuffer",
)

UNSUPPORTED_BUILTIN_DIRS = {
    "Atomics", "SharedArrayBuffer", "BigInt", "ArrayBuffer", "DataView",
    "TypedArray", "TypedArrayConstructors", "Map", "Set", "WeakMap", "WeakSet",
    "WeakRef", "FinalizationRegistry", "ShadowRealm", "Temporal", "Iterator",
    "DisposableStack", "AsyncDisposableStack", "SuppressedError",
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
    if meta["es5id"]:
        return "ES5"
    if meta["es6id"]:
        return "ES6"
    if rel_path.startswith("intl402/"):
        return "Intl402"
    if rel_path.startswith("annexB/"):
        return "AnnexB"
    if meta["features"]:
        return "ES2016+"
    return "ES2016+/Modern"


def is_unsupported_case(meta, rel_path: str):
    if rel_path.startswith("intl402/"):
        return "dir:intl402"
    if rel_path.startswith("staging/"):
        return "dir:staging"
    parts = rel_path.split("/")
    if len(parts) >= 2 and parts[0] == "built-ins" and parts[1] in UNSUPPORTED_BUILTIN_DIRS:
        return f"builtin:{parts[1]}"
    if "module" in meta["flags"]:
        return "flag:module"
    if "CanBlockIsFalse" in meta["flags"] or "CanBlockIsTrue" in meta["flags"]:
        return "flag:CanBlock"
    for feat in meta["features"]:
        if feat in UNSUPPORTED_FEATURES or any(feat.startswith(p) for p in UNSUPPORTED_FEATURE_PREFIXES):
            return f"feature:{feat}"
    return None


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
            # Deterministic uniform stride sampling across the full sorted list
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
        unsup = is_unsupported_case(meta, rel)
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
                "unsupported_reason": unsup,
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
    for ci in range(total_chunks):
        chunk = cases[ci * chunk_size:(ci + 1) * chunk_size]
        manifest = work_dir / f"{engine}_chunk_{ci:04d}.tsv"
        out_jsonl = work_dir / f"{engine}_chunk_{ci:04d}.jsonl"
        manifest.write_text("\n".join(f"{c['file']}\t{1 if c['strict'] else 0}" for c in chunk) + "\n", encoding="utf-8")

        proc = subprocess.run(
            base_args + [engine, str(test262_root), str(manifest), str(out_jsonl)],
            capture_output=True, text=True
        )
        for line in proc.stdout.splitlines():
            if line.startswith("[METASPACE"):
                m = re.search(r"used=([0-9.]+) MB", line)
                if m:
                    metaspace_peaks.append(float(m.group(1)))
        if proc.returncode != 0 or not out_jsonl.exists():
            # Mark entire chunk as crash if JVM died (e.g. Metaspace OOM)
            err = (proc.stderr or proc.stdout or f"exit={proc.returncode}").strip()[:180]
            for c in chunk:
                results[(c["file"], c["strict"])] = {"status": "FAIL_CRASH", "msg": f"JVM crash: {err}", "ms": 0.0}
        else:
            for line in out_jsonl.read_text(encoding="utf-8").splitlines():
                if not line.strip():
                    continue
                rec = json.loads(line)
                results[(rec["file"], rec["strict"])] = rec
        if (ci + 1) % 5 == 0 or (ci + 1) == total_chunks:
            elapsed = time.perf_counter() - t_start
            peak_ms = max(metaspace_peaks) if metaspace_peaks else 0.0
            print(f"[{engine}] chunk {ci+1}/{total_chunks} done ({len(results)}/{len(cases)} cases, {elapsed:.1f}s, peakMetaspace={peak_ms:.1f} MB)", flush=True)
    return results, metaspace_peaks


def summarize(engine: str, cases, results):
    counts = collections.Counter()
    by_top = collections.defaultdict(collections.Counter)
    by_sub = collections.defaultdict(collections.Counter)
    by_es = collections.defaultdict(collections.Counter)
    failures = []

    for c in cases:
        rec = results.get((c["file"], c["strict"]), {"status": "FAIL_CRASH", "msg": "missing"})
        raw_status = rec["status"]
        unsup = c["unsupported_reason"]
        if raw_status == "PASS":
            cat = "PASS"
        elif unsup is not None and engine == "magic":
            cat = "UNSUPPORTED_FEATURE"
        elif raw_status in ("FAIL_TIMEOUT", "FAIL_CRASH"):
            cat = "TIMEOUT_OR_CRASH"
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
                "unsupported_reason": unsup,
                "msg": rec.get("msg", ""),
            })

    total = len(cases)
    in_scope = total - counts["UNSUPPORTED_FEATURE"]
    return {
        "engine": engine,
        "total_cases": total,
        "passed": counts["PASS"],
        "unsupported_feature": counts["UNSUPPORTED_FEATURE"],
        "real_defect": counts["REAL_DEFECT"],
        "timeout_or_crash": counts["TIMEOUT_OR_CRASH"],
        "overall_pass_rate_pct": round(100.0 * counts["PASS"] / total, 2) if total else 0.0,
        "in_scope_cases": in_scope,
        "in_scope_pass_rate_pct": round(100.0 * counts["PASS"] / in_scope, 2) if in_scope else 0.0,
        "by_top_dir": {k: dict(v) for k, v in sorted(by_top.items())},
        "by_subdir": {k: dict(v) for k, v in sorted(by_sub.items())},
        "by_es_version": {k: dict(v) for k, v in sorted(by_es.items())},
        "failures": failures,
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--test262-dir", required=True)
    ap.add_argument("--out-dir", required=True)
    ap.add_argument("--chunk-size", type=int, default=500)
    ap.add_argument("--max-per-subdir", type=int, default=40, help="0 = full suite; >0 = deterministic stratified sample per subdir")
    ap.add_argument("--dirs", default="language,built-ins,annexB,intl402,staging")
    ap.add_argument("--timeout-ms", type=int, default=2000)
    ap.add_argument("--skip-hygiene", action="store_true")
    args = ap.parse_args()

    if not args.skip_hygiene:
        hygiene_check()

    test262_root = Path(args.test262_dir).resolve()
    t262_sha = subprocess.check_output(["git", "-C", str(test262_root), "rev-parse", "HEAD"], text=True).strip()
    magic_sha = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    cp = Path("/tmp/bench_cp.txt").read_text().strip()
    java_bin = os.environ.get("JAVA_HOME", str(Path.home() / "graalvm-21")) + "/bin/java"

    include_dirs = set(d.strip() for d in args.dirs.split(",") if d.strip())
    cases = collect_cases(test262_root, args.max_per_subdir, include_dirs)
    print(f"Collected {len(cases)} expanded test cases (strict+non-strict) from test262@{t262_sha[:12]} (max_per_subdir={args.max_per_subdir})")

    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    work_dir = Path("/tmp/test262_work")
    work_dir.mkdir(parents=True, exist_ok=True)

    magic_res, magic_meta = run_engine_chunks("magic", cases, test262_root, cp, java_bin, args.chunk_size, work_dir, args.timeout_ms)
    graal_res, graal_meta = run_engine_chunks("graal", cases, test262_root, cp, java_bin, args.chunk_size, work_dir, args.timeout_ms)

    magic_sum = summarize("magic", cases, magic_res)
    graal_sum = summarize("graal", cases, graal_res)

    report = {
        "date": time.strftime("%Y-%m-%d"),
        "magic_js_commit": magic_sha,
        "test262_commit": t262_sha,
        "max_per_subdir": args.max_per_subdir,
        "chunk_size": args.chunk_size,
        "timeout_ms": args.timeout_ms,
        "magic_metaspace_peak_mb": round(max(magic_meta), 1) if magic_meta else 0.0,
        "graal_metaspace_peak_mb": round(max(graal_meta), 1) if graal_meta else 0.0,
        "magic": {k: v for k, v in magic_sum.items() if k != "failures"},
        "graal": {k: v for k, v in graal_sum.items() if k != "failures"},
    }
    (out_dir / "test262_summary.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    (out_dir / "magic_failures.json").write_text(json.dumps(magic_sum["failures"], indent=2), encoding="utf-8")
    (out_dir / "graal_failures.json").write_text(json.dumps(graal_sum["failures"], indent=2), encoding="utf-8")

    print("\n================ TEST262 SUMMARY ================")
    print(f"test262 SHA : {t262_sha}")
    print(f"magic-js SHA: {magic_sha}")
    print(f"Total cases : {len(cases)} (strict + non-strict expanded)")
    print(f"MagicJS     : PASS={magic_sum['passed']} ({magic_sum['overall_pass_rate_pct']}% overall | {magic_sum['in_scope_pass_rate_pct']}% in-scope [{magic_sum['passed']}/{magic_sum['in_scope_cases']}])")
    print(f"              UNSUPPORTED_FEATURE={magic_sum['unsupported_feature']} | REAL_DEFECT={magic_sum['real_defect']} | TIMEOUT_OR_CRASH={magic_sum['timeout_or_crash']} | peakMetaspace={report['magic_metaspace_peak_mb']} MB")
    print(f"GraalJS ref : PASS={graal_sum['passed']} ({graal_sum['overall_pass_rate_pct']}% overall) | DEFECT={graal_sum['real_defect']} | TIMEOUT_OR_CRASH={graal_sum['timeout_or_crash']} | peakMetaspace={report['graal_metaspace_peak_mb']} MB")

    print("\n--- By Top-Level Directory (MagicJS vs GraalJS) ---")
    for d in sorted(magic_sum["by_top_dir"].keys()):
        m = magic_sum["by_top_dir"][d]
        g = graal_sum["by_top_dir"][d]
        mt = sum(m.values())
        m_in = mt - m.get("UNSUPPORTED_FEATURE", 0)
        mp = m.get("PASS", 0)
        gp = g.get("PASS", 0)
        in_str = f"{100.0*mp/m_in:5.1f}%" if m_in > 0 else "  N/A "
        print(f"  {d:12s} | cases={mt:5d} | Magic: {mp:5d} ({100.0*mp/mt:5.1f}% all, {in_str} in-scope, unsup={m.get('UNSUPPORTED_FEATURE',0):4d}, defect={m.get('REAL_DEFECT',0):4d}, to/cr={m.get('TIMEOUT_OR_CRASH',0):3d}) | Graal: {gp:5d} ({100.0*gp/mt:5.1f}%)")

    print("\n--- By ES Version (MagicJS vs GraalJS) ---")
    for v in sorted(magic_sum["by_es_version"].keys()):
        m = magic_sum["by_es_version"][v]
        g = graal_sum["by_es_version"][v]
        mt = sum(m.values())
        m_in = mt - m.get("UNSUPPORTED_FEATURE", 0)
        mp = m.get("PASS", 0)
        gp = g.get("PASS", 0)
        in_str = f"{100.0*mp/m_in:5.1f}%" if m_in > 0 else "  N/A "
        print(f"  {v:15s} | cases={mt:5d} | Magic: {mp:5d} ({100.0*mp/mt:5.1f}% all, {in_str} in-scope) | Graal: {gp:5d} ({100.0*gp/mt:5.1f}%)")


if __name__ == "__main__":
    main()

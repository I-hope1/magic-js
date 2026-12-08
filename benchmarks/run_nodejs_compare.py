#!/usr/bin/env python3
"""Interleaved MagicJS-CLI vs Node.js benchmark harness (same-session A/B, medians)."""
import json, os, re, statistics, subprocess, sys, time

JAVA = "/usr/bin/java"
WORKLOADS = {
    "oct_splay":   ("/tmp/perf/oct_splay.js", 3),
    "oct_deltablue": ("/tmp/perf/oct_deltablue.js", 3),
    "oct_richards": ("/tmp/perf/oct_richards.js", 3),
    "extra_intCrypto": ("/tmp/perf/extra_bench_10x.js", 3),
    "extra_polyDeltaBlue": ("/tmp/perf/extra_bench_10x.js", 3),
    "extra_rayTrace": ("/tmp/perf/extra_bench_10x.js", 3),
    "extra_navierDense": ("/tmp/perf/extra_bench_10x.js", 3),
}

def run_cmd(cmd, timeout=600):
    t0 = time.time()
    p = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    return p.stdout + p.stderr, time.time() - t0

def parse_magic(out, name):
    if name.startswith("extra_"):
        key = name.split("_", 1)[1]
        for line in out.splitlines():
            if line.startswith(key + " check="):
                ms = re.search(r"ms=([\d,]+)", line)
                if ms: return float(statistics.median([int(x) for x in ms.group(1).split(",")]))
        return None
    m = re.search(r"TOTAL_MS (\d+)", out)
    return float(m.group(1)) if m else None

def parse_node(out, name):
    if name.startswith("extra_"):
        return parse_magic(out, name)
    return parse_magic(out, name)

def main():
    jar = sys.argv[1] if len(sys.argv) > 1 else "/tmp/mj-work/build/libs/magic-js-1.0.0-all.jar"
    reps = int(sys.argv[2]) if len(sys.argv) > 2 else 3
    out_path = sys.argv[3] if len(sys.argv) > 3 else None
    results = {k: {"magic": [], "node": []} for k in WORKLOADS}
    for rep in range(reps):
        for name, (path, _) in WORKLOADS.items():
            mout, _ = run_cmd([JAVA, "-jar", jar, path])
            nout, _ = run_cmd(["node", path])
            mv, nv = parse_magic(mout, name), parse_node(nout, name)
            if mv is None: print("MISS magic", name, mout[-400:]); 
            if nv is None: print("MISS node", name, nout[-400:])
            if mv is not None: results[name]["magic"].append(mv)
            if nv is not None: results[name]["node"].append(nv)
        print(f"rep {rep+1}/{reps} done", flush=True)
    summary = {}
    print(f"{'workload':22s} {'magic(ms)':>10s} {'node(ms)':>9s} {'magic/node':>11s}")
    for name, r in results.items():
        mm = statistics.median(r["magic"]) if r["magic"] else None
        nn = statistics.median(r["node"]) if r["node"] else None
        summary[name] = {"magic": mm, "node": nn, "ratio": (mm / nn) if (mm and nn) else None}
        if mm and nn:
            print(f"{name:22s} {mm:10.1f} {nn:9.1f} {mm/nn:11.2f}x")
    if out_path:
        json.dump(summary, open(out_path, "w"), indent=2)
        print("saved", out_path)

if __name__ == "__main__":
    main()

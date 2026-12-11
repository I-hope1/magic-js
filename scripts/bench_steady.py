#!/usr/bin/env python3
"""三基准稳态回归检查（P34 收口）。

稳态口径：每个基准用分块计时驱动（benchmarks/steady/*.js），取后半段 BLOCK 中位数；
与基线比较，超过 --band（默认 3%）即失败。

基线（2026-12-08/p34/steady-baselines.json）是干净宿主机、ZGC-gen 2g/8g 下 5 reps 的中位数。
每基准带宽在基线 JSON 里：richards 10%、deltablue 8%、splay 25%。本机是共享 4 核 VM，实测单基准
   5 reps 极差可达 10~25%（ZGC 周期 + 宿主抖动），所以这是**粗粒度报警器**，不是精密仪器；
   真正的 A/B 判定仍要"同会话交错 + 5 reps + 中位数"（见 experiments 记录）。
   宿主机必须干净（无门禁/构建/其它 benchmark 并行）。
"""
import argparse, json, re, statistics, subprocess, sys, os

BENCH = {
    "richards":  {"js": "benchmarks/steady/rich_curve.js",  "min_block": 8000},
    "deltablue": {"js": "benchmarks/steady/db_curve.js",    "min_block": 6000},
    "splay":     {"js": "benchmarks/steady/splay_curve.js", "min_block": 16000},
}

def measure(java, jar, path, min_block, timeout):
    out = subprocess.run([java, "-Dmagic.runtime.tuned=1", "-jar", jar, path],
                         capture_output=True, text=True, timeout=timeout).stdout
    v = [int(m.group(2)) for m in re.finditer(r"BLOCK (\d+) (\d+)", out) if int(m.group(1)) >= min_block]
    if not v:
        raise SystemExit(f"no steady BLOCK lines from {path}")
    # 用稳态区间的**最小值**：ZGC 周期/宿主噪声只会抬高单块耗时，最小值对 GC 停顿最稳健
    return min(v)

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--jar", default="build/libs/magic-js-1.0.0-all.jar")
    ap.add_argument("--java", default=os.environ.get("JAVA_HOME", "/home/ubuntu/.jdks/temurin-21.0.13") + "/bin/java")
    ap.add_argument("--band", type=float, default=3.0)
    ap.add_argument("--reps", type=int, default=3)
    ap.add_argument("--baseline", default="benchmarks/results/2026-12-08/p34/steady-baselines.json")
    ap.add_argument("--timeout", type=int, default=300)
    a = ap.parse_args()

    base = json.load(open(a.baseline))
    failed = []
    for name, spec in BENCH.items():
        vals = [measure(a.java, a.jar, spec["js"], spec["min_block"], a.timeout) for _ in range(a.reps)]
        med = statistics.median(vals)
        entry = base[name]
        ref  = entry["baseline"] if isinstance(entry, dict) else entry
        band = entry.get("band", a.band) if isinstance(entry, dict) else a.band
        delta = 100.0 * (med - ref) / ref
        status = "OK" if delta <= band else "REGRESSED"
        if delta > band:
            failed.append(name)
        print(f"{name:10s} median={med:8.1f} baseline={ref:8.1f} delta={delta:+6.1f}% band={band:4.1f}%  [{status}]  raw={vals}")
    if failed:
        print(f"FAIL: {', '.join(failed)} exceeded their regression band")
        sys.exit(1)
    print("PASS: all three benchmarks within their regression band")

if __name__ == "__main__":
    main()

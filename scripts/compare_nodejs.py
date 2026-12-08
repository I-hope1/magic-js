#!/usr/bin/env python3
"""MagicJS CLI vs Node.js 性能对比基准（同一会话内交错 A/B，取中位数）。

用法:
    python3 scripts/compare_nodejs.py [--jar build/libs/magic-js-1.0.0-all.jar] \
        [--reps 3] [--json benchmarks/results/2026-12-08/nodejs-compare/result.json]

说明:
  * 只做**同一会话内交错**对比：每轮依次跑 MagicJSCLI、node，跨会话/跨机器绝对值不可比。
  * 工作负载来自仓库内 Octane 子集（splay/deltablue/richards）与 extra_bench_10x.js；
    每轮迭代次数在下方 WORKLOADS 调整，目标是单次测量落在几十毫秒~数秒量级。
  * Octane 文件只提供 BenchmarkSuite 定义，这里在临时目录里拼接 base.js + 用例 + 统一 driver，
    两个引擎执行完全相同的 JS 文件，输出相同的 TOTAL_MS / ms=... 文本，便于解析。
  * MagicJS 侧为 `java -jar <cliJar>`（含 JVM 启动），但计时来自脚本内部 Date.now()，
    因此衡量的是引擎稳态执行时间，不含进程启动/类加载。
"""

import argparse
import json
import os
import re
import statistics
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
OCTANE = REPO / "src/test/resources/benchmarks/octane"
EXTRA_BENCH = REPO / "src/test/resources/benchmarks/extra_bench_10x.js"

# Octane 用例 -> (迭代次数, 期望输出标记)
OCTANE_WORKLOADS = {
    "oct_splay": 400,
    "oct_deltablue": 4000,
    "oct_richards": 600,
}
EXTRA_WORKLOADS = ["intCrypto", "polyDeltaBlue", "rayTrace", "navierDense"]

DRIVER = """
var __bench = BenchmarkSuite.suites[0].benchmarks[0];
__bench.Setup();
var __t0 = Date.now();
for (var __i = 0; __i < __ITER__; __i++) __bench.run();
__bench.TearDown();
console.log("TOTAL_MS " + (Date.now() - __t0));
"""


def build_workloads(tmpdir):
    """生成两个引擎共用的 JS 工作负载文件，返回 {name: path}。"""
    files = {}
    for name, iters in OCTANE_WORKLOADS.items():
        bench = name[len("oct_"):]
        src = OCTANE / (bench + ".js")
        if bench == "navier-stokes":
            src = OCTANE / "navier-stokes.js"
        combined = tmpdir / (name + ".js")
        text = (OCTANE / "base.js").read_text() + "\n" + src.read_text()
        text += DRIVER.replace("__ITER__", str(iters))
        combined.write_text(text)
        files[name] = combined
    for name in EXTRA_WORKLOADS:
        files["extra_" + name] = EXTRA_BENCH
    return files


def run(cmd, timeout=1800):
    p = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    return p.stdout + p.stderr


def parse_octane(out):
    m = re.search(r"TOTAL_MS (\d+)", out)
    return float(m.group(1)) if m else None


def parse_extra(out, name):
    for line in out.splitlines():
        if line.startswith(name + " check="):
            m = re.search(r"ms=([\d,]+)", line)
            if m:
                return float(statistics.median([int(x) for x in m.group(1).split(",")]))
    return None


def parse(out, name):
    if name.startswith("extra_"):
        return parse_extra(out, name[len("extra_"):])
    return parse_octane(out)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--jar", default=str(REPO / "build/libs/magic-js-1.0.0-all.jar"))
    ap.add_argument("--java", default="java")
    ap.add_argument("--node", default="node")
    ap.add_argument("--reps", type=int, default=3)
    ap.add_argument("--json", default=None)
    args = ap.parse_args()

    if not Path(args.jar).exists():
        sys.exit("缺少 CLI jar: %s（先运行 bash gradlew cliJar）" % args.jar)
    try:
        node_ver = subprocess.run([args.node, "--version"], capture_output=True, text=True).stdout.strip()
    except FileNotFoundError:
        sys.exit("未找到 node（对比基线需要 Node.js）")

    tmpdir = Path(tempfile.mkdtemp(prefix="magic-nodejs-"))
    files = build_workloads(tmpdir)
    results = {name: {"magic": [], "node": []} for name in files}

    for rep in range(args.reps):
        for name, path in files.items():
            mout = run([args.java, "-jar", args.jar, str(path)])
            nout = run([args.node, str(path)])
            mv, nv = parse(mout, name), parse(nout, name)
            if mv is None:
                print("WARN magic 解析失败:", name, mout[-300:].replace("\n", " "), file=sys.stderr)
            if nv is None:
                print("WARN node 解析失败:", name, nout[-300:].replace("\n", " "), file=sys.stderr)
            if mv is not None:
                results[name]["magic"].append(mv)
            if nv is not None:
                results[name]["node"].append(nv)
        print("rep %d/%d done" % (rep + 1, args.reps), flush=True)

    summary = {}
    print("%-22s %10s %10s %11s" % ("workload", "magic(ms)", "node(ms)", "magic/node"))
    for name, r in results.items():
        mm = statistics.median(r["magic"]) if r["magic"] else None
        nn = statistics.median(r["node"]) if r["node"] else None
        ratio = (mm / nn) if (mm and nn) else None
        summary[name] = {"magic_ms": mm, "node_ms": nn, "ratio": ratio,
                         "magic_samples": r["magic"], "node_samples": r["node"]}
        if ratio is not None:
            print("%-22s %10.1f %10.1f %10.2fx" % (name, mm, nn, ratio))

    if args.json:
        out = Path(args.json)
        out.parent.mkdir(parents=True, exist_ok=True)
        payload = {"node_version": node_ver,
                   "magic_jar": str(Path(args.jar).resolve()),
                   "reps": args.reps, "workloads": summary}
        out.write_text(json.dumps(payload, indent=2, ensure_ascii=False) + "\n")
        print("saved", out)


if __name__ == "__main__":
    main()

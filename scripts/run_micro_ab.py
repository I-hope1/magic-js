#!/usr/bin/env python3
"""微基准 A/B 工具：在两个 MagicJS CLI jar 之间做逐项交错的重复测量对比。

用法:
    python3 scripts/run_micro_ab.py --a <jarA> --b <jarB> [--reps 5] [--dir benchmarks/micro]

每个 .js 文件需要打印形如 `NAME_MS 123` 或 `TOTAL_MS 123` 的耗时行；脚本对每个
workload、每个重复轮次按 A/B 交替执行，最终输出各项中位数与相对变化百分比。
"""
import argparse
import pathlib
import re
import statistics
import subprocess
import sys

PATTERN = re.compile(r'([A-Z_]+_MS)\s+(\d+)')


def run(jar, path):
    proc = subprocess.run(['java', '-jar', jar, str(path)], capture_output=True, text=True)
    if proc.returncode != 0:
        print(f'[warn] {path.name} failed on {jar}: {proc.stderr.strip()[:200]}', file=sys.stderr)
        return {}
    return {m.group(1): int(m.group(2)) for m in PATTERN.finditer(proc.stdout)}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--a', required=True, help='baseline jar')
    ap.add_argument('--b', required=True, help='candidate jar')
    ap.add_argument('--reps', type=int, default=5)
    ap.add_argument('--dir', default='benchmarks/micro')
    args = ap.parse_args()

    files = sorted(pathlib.Path(args.dir).glob('*.js'))
    if not files:
        sys.exit(f'no .js workloads under {args.dir}')

    samples = {}
    for rep in range(args.reps):
        for name, jar in (('A', args.a), ('B', args.b)):
            for path in files:
                for metric, ms in run(jar, path).items():
                    samples.setdefault((path.name, metric), {}).setdefault(name, []).append(ms)

    print(f'{"workload":34s} {"metric":12s} {"A(ms)":>9s} {"B(ms)":>9s} {"delta":>8s}')
    for (workload, metric), groups in sorted(samples.items()):
        a, b = groups.get('A'), groups.get('B')
        if not a or not b:
            continue
        ma, mb = statistics.median(a), statistics.median(b)
        delta = (mb - ma) / ma * 100.0 if ma else 0.0
        print(f'{workload:34s} {metric:12s} {ma:9.1f} {mb:9.1f} {delta:+7.1f}%')


if __name__ == '__main__':
    main()

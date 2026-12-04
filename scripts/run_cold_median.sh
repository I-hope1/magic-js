#!/usr/bin/env bash
# Standalone whole-process wall-clock cold-start median runner (bypasses JMH ForkedMain).
# Usage: bash scripts/run_cold_median.sh <label> <runs> <command...>
set -euo pipefail
LABEL="$1"; RUNS="$2"; shift 2
python3 - "$LABEL" "$RUNS" "$@" << 'PYEOF'
import subprocess, sys, time, statistics

label = sys.argv[1]
runs = int(sys.argv[2])
cmd = sys.argv[3:]
times = []
for _ in range(runs):
    t0 = time.perf_counter()
    subprocess.run(cmd, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
    times.append((time.perf_counter() - t0) * 1000.0)
times.sort()
med = statistics.median(times)
p25 = times[len(times)//4]
p75 = times[(3*len(times))//4]
print(f"{label:36s} (n={runs:2d}): median={med:7.1f} ms | IQR=[{p25:7.1f}, {p75:7.1f}] ms | min={times[0]:6.1f} max={times[-1]:6.1f}")
PYEOF

#!/usr/bin/env bash
# magic-js GC 对比矩阵（1G 堆、无预触）：G1 默认 / G1(现网调参) / G1(紧目标 16ms) / ZGC / Parallel / Shenandoah(分代)
# 用法: bash docs/zgc-eval/run-matrix.sh
set -u
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$SCRIPT_DIR/../.." || exit 1
JAR=build/libs/magic-js-1.0.0-all.jar
OUT=${OUT:-.zgc-eval}
mkdir -p "$OUT"
COMMON="-Xms1g -Xmx1g"

run_cfg() {
  local name="$1"; shift
  local flags="$*"
  for r in 1 2 3; do
    local log="$OUT/gc-$name-$r.log"
    rm -f "$log"
    java $COMMON $flags -Xlog:gc:file="$log" -jar "$JAR" "$SCRIPT_DIR/workload.js" > "$OUT/out-$name-$r.txt" 2>&1
    local total
    total=$(grep -o 'rounds-total=[0-9]*ms' "$OUT/out-$name-$r.txt" | head -1)
    local maxpause
    maxpause=$(grep 'Pause' "$log" 2>/dev/null | grep -o '[0-9.]*ms$' | sed 's/ms$//' | sort -g | tail -1)
    echo "cfg=$name run=$r js_${total} stw_max=${maxpause:-na}ms"
  done
}

run_cfg g1-default ""
run_cfg g1-tuned "-XX:+UseG1GC -XX:MaxGCPauseMillis=130 -XX:+ParallelRefProcEnabled -XX:+UnlockExperimentalVMOptions -XX:G1MixedGCLiveThresholdPercent=75 -XX:G1HeapWastePercent=5"
run_cfg g1-tight "-XX:+UseG1GC -XX:MaxGCPauseMillis=16 -XX:+ParallelRefProcEnabled"
run_cfg zgc "-XX:+UseZGC"
run_cfg parallel "-XX:+UseParallelGC"
run_cfg shengen "-XX:+UseShenandoahGC -XX:+UnlockExperimentalVMOptions -XX:ShenandoahGCMode=generational"

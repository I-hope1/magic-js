#!/usr/bin/env bash
# 大活集场景（4G + AlwaysPreTouch）：吞吐、STW 停顿与 800 帧的帧时间分布。
# 用法: bash docs/zgc-eval/run-frames.sh
set -u
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$SCRIPT_DIR/../.." || exit 1
JAR=build/libs/magic-js-1.0.0-all.jar
OUT=${OUT:-.zgc-eval}
mkdir -p "$OUT"
COMMON="-Xms4g -Xmx4g -XX:+AlwaysPreTouch"

run_cfg() {
  local name="$1" wl="$2"; shift 2
  local flags="$*"
  for r in 1 2; do
    local log="$OUT/gc-$name-$wl-$r.log"
    rm -f "$log"
    java $COMMON $flags -Xlog:gc:file="$log" -jar "$JAR" "$SCRIPT_DIR/$wl" > "$OUT/out-$name-$wl-$r.txt" 2>&1
    local line
    line=$(grep -E 'rounds-total|frames=' "$OUT/out-$name-$wl-$r.txt" | tail -1)
    local maxpause
    maxpause=$(grep 'Pause' "$log" 2>/dev/null | grep -o '[0-9.]*ms$' | sed 's/ms$//' | sort -g | tail -1)
    echo "[$wl] $name run=$r $line stw_max=${maxpause:-na}ms"
  done
}

G1T="-XX:+UseG1GC -XX:MaxGCPauseMillis=130 -XX:+ParallelRefProcEnabled -XX:+UnlockExperimentalVMOptions -XX:G1MixedGCLiveThresholdPercent=75 -XX:G1HeapWastePercent=5"
G1S="-XX:+UseG1GC -XX:MaxGCPauseMillis=16 -XX:+ParallelRefProcEnabled"
SG="-XX:+UseShenandoahGC -XX:+UnlockExperimentalVMOptions -XX:ShenandoahGCMode=generational"

run_cfg g1-tuned workload-liveset.js "$G1T"
run_cfg g1-tight workload-liveset.js "$G1S"
run_cfg zgc      workload-liveset.js "-XX:+UseZGC"
run_cfg shengen  workload-liveset.js "$SG"
run_cfg g1-tuned workload-frames.js "$G1T"
run_cfg g1-tight workload-frames.js "$G1S"
run_cfg zgc      workload-frames.js "-XX:+UseZGC"
run_cfg shengen  workload-frames.js "$SG"

#!/usr/bin/env bash
# Hygienic JMH runner: aborts if any live Java process exists or 1-min loadavg is high,
# and always enforces -foe true (fail on benchmark error/assertion).
set -euo pipefail
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO_ROOT"

LIVE_JAVA=$(ps -eo pid,stat,comm,args | awk '$2 !~ /Z/ && $3 == "java" {print}' || true)
if [[ -n "$LIVE_JAVA" ]]; then
  echo "ABORT [hygiene]: Live Java processes detected:" >&2
  echo "$LIVE_JAVA" >&2
  exit 2
fi

LOAD1=$(awk '{print $1}' /proc/loadavg)
RUNNABLE=$(awk '{split($4,a,"/"); print a[1]}' /proc/loadavg)
echo "[hygiene] OK: 0 live Java procs, loadavg1=$LOAD1, runnable=$RUNNABLE, pwd=$PWD"
if awk -v l="$LOAD1" 'BEGIN { exit !(l > 2.5) }'; then
  echo "[hygiene] Waiting 10s for 1-min loadavg ($LOAD1) to settle..."
  sleep 10
  LOAD1=$(awk '{print $1}' /proc/loadavg)
  echo "[hygiene] After wait: loadavg1=$LOAD1"
  if awk -v l="$LOAD1" 'BEGIN { exit !(l > 2.5) }'; then
    echo "ABORT [hygiene]: loadavg1=$LOAD1 still > 2.5" >&2
    exit 3
  fi
fi

JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}java"
if [[ ! -f /tmp/bench_cp.txt ]]; then
  echo "ERROR: /tmp/bench_cp.txt missing. Generate classpath via Gradle :benchmarks:dumpCp first." >&2
  exit 4
fi
CP=$(cat /tmp/bench_cp.txt)
exec "$JAVA_BIN" -cp "$CP" org.openjdk.jmh.Main -foe true "$@"

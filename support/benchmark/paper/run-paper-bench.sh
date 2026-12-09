#!/usr/bin/env bash
# P10: turn the paper's single-sample numbers into medians and ranges.
#
# `CdcPaperAblationAndCeilingSpec` prints its tables to stdout and asserts only on structural
# invariants, so a single run tells you what happened once. This script runs it N times, keeps every
# raw log, and hands them to `aggregate-paper-bench.py`, which emits the JSON the paper's tables are
# generated from. Nothing here tunes the workload; repetition is the only change.
#
# Usage:
#   support/benchmark/paper/run-paper-bench.sh [repetitions]
#
# Output:
#   support/benchmark/paper/<date>/run-<n>.log      raw output, one file per repetition
#   support/benchmark/paper/<date>/results.json     parsed samples
#   support/benchmark/paper/<date>/summary.md       median / min / max per metric, for the paper
set -uo pipefail

REPS=${1:-3}
ROOT=$(cd "$(dirname "$0")/../../.." && pwd)
DATE=$(date +%Y-%m-%d)
OUT="$ROOT/support/benchmark/paper/$DATE"
mkdir -p "$OUT"

cd "$ROOT" || exit 1

echo "=== P10: $REPS repetitions of CdcPaperAblationAndCeilingSpec ==="
echo "output: $OUT"

# Refuse to run alongside another instance: two JVMs benchmarking at once is exactly the contention
# this script exists to quantify, and mixing it in silently would defeat the purpose.
# `mkdir` is the portable atomic lock: macOS has no `flock`, and the Linux node has no `shlock`.
if ! mkdir "$OUT/.lock" 2>/dev/null; then
  echo "FAIL: another run holds $OUT/.lock (remove it if a run died)"
  exit 1
fi
trap 'rmdir "$OUT/.lock" 2>/dev/null' EXIT

# A throughput number without the machine's load beside it is not reproducible, it is a rumour. The
# load average goes into the same log as the samples.
{
  echo "date: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "host: $(uname -sm)"
  echo "cpus: $(sysctl -n hw.ncpu 2>/dev/null || nproc 2>/dev/null)"
  echo "load_before: $(uptime)"
} >"$OUT/conditions.txt"

for i in $(seq 1 "$REPS"); do
  echo "--- repetition $i/$REPS ---"
  echo "load_before rep $i: $(uptime)" >>"$OUT/conditions.txt"
  sbt -Dsbt.offline=true --batch "pekko-cdc-worker/testOnly *CdcPaperAblationAndCeilingSpec" \
    >"$OUT/run-$i.log" 2>&1
  rc=$?
  if [ $rc -ne 0 ]; then
    echo "repetition $i exited $rc; keeping the log at $OUT/run-$i.log"
    tail -20 "$OUT/run-$i.log"
    exit 1
  fi
  echo "load_after  rep $i: $(uptime)" >>"$OUT/conditions.txt"
  grep -c "PAPER-" "$OUT/run-$i.log" | xargs -I{} echo "  $i: {} PAPER markers"
done

python3 "$ROOT/support/benchmark/paper/aggregate-paper-bench.py" "$OUT"

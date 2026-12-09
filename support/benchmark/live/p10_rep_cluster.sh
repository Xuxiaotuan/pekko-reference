#!/usr/bin/env bash
# P10 (cluster half): repeat the two head-to-head scenarios that the paper still quotes from a single
# run — single-table snapshot, and sustained-stress latency.
#
# Each repetition runs the *whole* arm (`full_flink.sh` / `full_pekko.sh`), because those scripts are
# the validated ones and they reset tables and truncate the ledger themselves. Extra scenarios (burst)
# come along for free and are kept, since a claim is cheaper to defend with three samples than one.
#
# Output: /tmp/flink-bench/results/p10/<arm>-rep<k>/  (the arm's own JSON, verbatim)
set -uo pipefail
source /tmp/flink-bench/env.sh
cd /tmp/flink-bench || exit 1

REPS=${1:-3}
OUT=results/p10
mkdir -p "$OUT"

if ! mkdir "$OUT/.lock" 2>/dev/null; then
  echo "FAIL: another p10 run holds $OUT/.lock"
  exit 1
fi
trap 'rmdir "$OUT/.lock" 2>/dev/null' EXIT

{
  echo "date: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "node: $(hostname) cores=$(nproc)"
  echo "load_before: $(uptime)"
} >"$OUT/conditions.txt"

for rep in $(seq 1 "$REPS"); do
  echo "########## repetition $rep/$REPS ##########"
  echo "load_before flink rep $rep: $(uptime)" >>"$OUT/conditions.txt"
  ./full_flink.sh >"$OUT/flink-rep$rep.log" 2>&1
  echo "  flink rep $rep rc=$?"
  rm -rf "$OUT/flink-rep$rep"
  [ -d results/full ] && mv results/full "$OUT/flink-rep$rep"
  echo "load_after flink rep $rep: $(uptime)" >>"$OUT/conditions.txt"

  echo "load_before pekko rep $rep: $(uptime)" >>"$OUT/conditions.txt"
  ./full_pekko.sh >"$OUT/pekko-rep$rep.log" 2>&1
  echo "  pekko rep $rep rc=$?"
  rm -rf "$OUT/pekko-rep$rep"
  [ -d results/full ] && mv results/full "$OUT/pekko-rep$rep"
  echo "load_after pekko rep $rep: $(uptime)" >>"$OUT/conditions.txt"
done

echo "P10_CLUSTER_DONE reps=$REPS"

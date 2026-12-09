#!/bin/bash
# Drives repetitions of the dynamic-table-addition comparison, one at a time.
#
# Usage: ./run_dyn.sh <outdir> arm:rep [arm:rep ...]
#        ./run_dyn.sh results/p9_4b pekko:1 flink:1 flink:2 flink:3
#
# Two guards, both learned the hard way on 2026-12-10:
#
#   * a lock directory, because a driver I believed I had killed kept running and overwrote
#     `pekko-rep1.json` with its own broken result (old table names, `healthy_rows_during_add=-2084`
#     because the tables had been recreated under it). A JSON that silently describes a different run
#     is worse than no JSON;
#   * a caller-supplied output directory, so a re-run never lands on top of an earlier one. Comparing
#     runs is then a diff of two directories instead of an argument about which file is which.
set -u
cd /tmp/flink-bench
source ./env.sh >/dev/null 2>&1

OUT=${1:?output directory required}
shift
mkdir -p "$OUT"

LOCK="$OUT/.driver.lock"
if ! mkdir "$LOCK" 2>/dev/null; then
  echo "[driver] another driver holds $LOCK; refusing to start (remove it if a run died)" >&2
  exit 1
fi
trap 'rmdir "$LOCK" 2>/dev/null' EXIT

echo "[driver] $(date +%H:%M:%S) out=$OUT"
for r in "$@"; do
  arm=${r%%:*}
  rep=${r##*:}
  echo "[driver] $(date +%H:%M:%S) arm=$arm rep=$rep"
  ./p9_4_dynamic_add.py --arm "$arm" --rep "$rep" --out "$OUT/${arm}-rep${rep}.json" \
    > "$OUT/${arm}-rep${rep}.log" 2>&1
  rc=$?
  echo "[driver] $(date +%H:%M:%S) arm=$arm rep=$rep exit=$rc"
done
echo "[driver] ALL_DONE"

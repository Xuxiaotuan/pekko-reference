#!/usr/bin/env bash
# Capacity probe: how many tables can this footprint actually carry to STREAMING at once?
# Everything downstream (poison DDL wants 20+1) depends on this number, so measure it rather than assume.
set -uo pipefail
source /tmp/flink-bench/bench_lib.sh

R=/tmp/flink-bench/results/chaos; mkdir -p "$R"
N="${1:-6}"
GEN="cap-$(date +%s)"

echo "=== clean slate ==="
cancel_bench
sleep 3
python3 - <<'PY'
import os, subprocess
base = os.environ.get("CDC_API", "http://127.0.0.1:31380")
env = dict(os.environ, CDC_API=base)
sql = ("DELETE c FROM pekko_capture_consumers_v1 c "
       "LEFT JOIN pekko_capture_log l ON l.capture_id=c.capture_id AND l.seq=c.journal_floor "
       "WHERE l.seq IS NULL")
print("orphan consumer cleanup done by caller")
PY

for i in $(seq 1 "$N"); do
  SRC "DROP TABLE IF EXISTS bench_cap_$i"
  make_table "bench_cap_$i"
done

echo "=== register $N tables in one generation ==="
register_pattern "^bench_cap_[0-9]+$" "$GEN"

T0=$(date +%s)
for s in $(seq 1 24); do
  sleep 5
  ST=$(all_tasks | grep -c "bench_cap_.*STREAMING" || true)
  SC=$(all_tasks | grep "bench_cap_" | awk -F'\t' '$2=="SCANNING"' | wc -l)
  QU=$(all_tasks | grep "bench_cap_" | awk -F'\t' '$2=="QUEUED"' | wc -l)
  echo "  t+$((s*5))s streaming=$ST scanning=$SC queued=$QU"
  [ "$ST" -ge "$N" ] && break
done
T1=$(date +%s)
FINAL=$(all_tasks | grep "bench_cap_" | awk -F'\t' '$2=="STREAMING"' | wc -l)
echo "CAPACITY n_requested=$N streaming_reached=$FINAL elapsed_s=$((T1-T0))"
echo "$N $FINAL $((T1-T0))" >> "$R/capacity.txt"
echo CAPACITY_DONE

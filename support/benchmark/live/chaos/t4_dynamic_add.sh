#!/usr/bin/env bash
# Experiment 4: dynamic table add to first row.
#
# Measures the full operator-visible path: POST the batch-subscribe API for one new table, then poll the
# target until the first row for that subscription is visible. This is what "add a table" costs an operator.
set -uo pipefail
source /tmp/flink-bench/bench_lib.sh

R=/tmp/flink-bench/results/chaos; mkdir -p "$R"
OUT="$R/dynamic_add.txt"
: > "$OUT"

run_once() {
  local idx="$1"
  local T="bench_dyn_$idx"
  local GEN="dyn-$idx-$(date +%s)"
  SRC "DROP TABLE IF EXISTS $T"; TGT "DROP TABLE IF EXISTS ${T}_mirror"
  make_table "$T"
  # One row must exist so that "first row visible" is well defined.
  SRC "INSERT INTO $T VALUES ($((60000000 + idx * 1000)), 1, 'seed', UNIX_TIMESTAMP()*1000)" >/dev/null 2>&1

  local t0 t1 phase n
  t0=$(date +%s%3N)
  register_pattern "^${T}$" "$GEN" >/dev/null
  # Poll for the target row; also record when the task reaches STREAMING for reference.
  local streaming_ms=""
  for i in $(seq 1 300); do
    n=$(TGT "SELECT COUNT(*) FROM ${T}_mirror")
    if [ "${n:-0}" -ge 1 ]; then
      t1=$(date +%s%3N)
      echo "$T first_row_ms=$((t1-t0)) streaming_ms=${streaming_ms:-na}" | tee -a "$OUT"
      return 0
    fi
    if [ -z "$streaming_ms" ]; then
      phase=$(phase_of "$T")
      [ "$phase" = "STREAMING" ] && streaming_ms=$(( $(date +%s%3N) - t0 ))
    fi
    sleep 0.1
  done
  t1=$(date +%s%3N)
  echo "$T TIMEOUT after $((t1-t0))ms phase=$(phase_of "$T")" | tee -a "$OUT"
}

echo "=== dynamic add: 5 independent tables ==="
for k in 1 2 3 4 5; do
  run_once "$k"
done

echo "=== summary ==="
python3 - "$OUT" <<'PY'
import re, statistics, sys
vals = []
for line in open(sys.argv[1]):
    m = re.search(r'first_row_ms=(\d+)', line)
    if m:
        vals.append(int(m.group(1)))
if vals:
    vals.sort()
    print(f"n={len(vals)} min={vals[0]} median={int(statistics.median(vals))} max={vals[-1]} ms")
else:
    print("no successful samples")
PY
echo DYNAMIC_ADD_DONE

#!/usr/bin/env bash
# Full Flink CDC 3.6 arm: same three scenarios, same tables shape, id-scoped counting.
set -uo pipefail
source /tmp/flink-bench/env.sh
cd /tmp/flink-bench
R=results/full
mkdir -p "$R"
JM=$(kubectl -n bigdata-lab get pods -l app=flink-bench-jm -o jsonpath="{.items[0].metadata.name}")

cancel_jobs() {
  kubectl -n bigdata-lab exec "$JM" -- /opt/flink/bin/flink list 2>/dev/null \
    | grep flink-cdc | awk "{print \$4}" \
    | while read -r j; do kubectl -n bigdata-lab exec "$JM" -- /opt/flink/bin/flink cancel "$j" >/dev/null 2>&1 || true; done
  for _ in $(seq 1 40); do
    kubectl -n bigdata-lab exec "$JM" -- /opt/flink/bin/flink list 2>/dev/null | grep -q "No running jobs" && break
    sleep 2
  done
}

wait_running() {
  for _ in $(seq 1 120); do
    kubectl -n bigdata-lab exec "$JM" -- /opt/flink/bin/flink list 2>/dev/null | grep -q "(RUNNING)" && return 0
    sleep 2
  done
  echo "TIMEOUT waiting for job to reach RUNNING"; return 1
}

echo "=== [F1] 128k snapshot (parallelism 1) ==="
cancel_jobs
./reset_pair.sh bench_f_snap >/dev/null 2>&1
python3 bench.py seed --table bench_f_snap --rows 128000 >/dev/null 2>&1
( python3 bench.py watch --table bench_f_snap_mirror --rows 128000 --timeout 1500 \
    --out "$R/flink_snapshot_p1.json" >/dev/null 2>&1 ) &
WATCH=$!
./flink_job.sh bench_f_snap 6411-6414 > "$R/flink_snap_p1_submit.log" 2>&1
wait $WATCH
python3 -c "
import json; d=json.load(open(\"$R/flink_snapshot_p1.json\"))
print(\"snapshot p1: complete=%ss first=%ss rows/s=%s\"%(d[\"complete_seconds\"],d[\"first_row_seconds\"],d[\"rows_per_sec_total\"]))
" 2>/dev/null || echo "snapshot p1 parse failed"

echo "=== [F2] 5k burst (37 tx x 135, gap 5ms) ==="
cancel_jobs
./reset_pair.sh bench_f_b5k >/dev/null 2>&1
./flink_job.sh bench_f_b5k 6421-6424 > "$R/flink_b5k_submit.log" 2>&1
wait_running || exit 1
sleep 15
python3 bench.py burst --arm warmup --table bench_f_b5k --pod-label flink-bench \
  --txns 15 --rows-per-tx 135 --gap-ms 5 --id-base 940000 --timeout 120 --out "$R/flink_b5k_warmup.json" >/dev/null 2>&1 || true
sleep 3
python3 bench.py burst --arm flink --table bench_f_b5k --pod-label flink-bench \
  --txns 37 --rows-per-tx 135 --gap-ms 5 --id-base 9500000 --timeout 400 \
  --out "$R/flink_burst5k.json" 2>&1 | tail -6

echo "=== [F3] 20k stress (148 tx x 135, gap 0) ==="
cancel_jobs
./reset_pair.sh bench_f_st >/dev/null 2>&1
./flink_job.sh bench_f_st 6431-6434 > "$R/flink_st_submit.log" 2>&1
wait_running || exit 1
sleep 15
python3 bench.py burst --arm warmup --table bench_f_st --pod-label flink-bench \
  --txns 15 --rows-per-tx 135 --gap-ms 5 --id-base 960000 --timeout 120 --out "$R/flink_st_warmup.json" >/dev/null 2>&1 || true
sleep 3
python3 bench.py burst --arm flink --table bench_f_st --pod-label flink-bench \
  --txns 148 --rows-per-tx 135 --gap-ms 0 --id-base 9700000 --timeout 600 \
  --out "$R/flink_stress.json" 2>&1 | tail -6

cancel_jobs
echo FULL_FLINK_DONE

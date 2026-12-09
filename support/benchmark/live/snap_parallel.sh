#!/usr/bin/env bash
# Flink 128k snapshot at a given parallelism, so the snapshot comparison is not confounded by it.
set -uo pipefail
source /tmp/flink-bench/env.sh
cd /tmp/flink-bench
R=results/full
P="${1:?parallelism}"
JM=$(kubectl -n bigdata-lab get pods -l app=flink-bench-jm -o jsonpath="{.items[0].metadata.name}")
T="bench_f_snap_p${P}"

kubectl -n bigdata-lab exec "$JM" -- /opt/flink/bin/flink list 2>/dev/null | grep flink-cdc | awk "{print \$4}" \
  | while read -r j; do kubectl -n bigdata-lab exec "$JM" -- /opt/flink/bin/flink cancel "$j" >/dev/null 2>&1 || true; done
for _ in $(seq 1 40); do kubectl -n bigdata-lab exec "$JM" -- /opt/flink/bin/flink list 2>/dev/null | grep -q "No running jobs" && break; sleep 2; done

./reset_pair.sh "$T" >/dev/null 2>&1
python3 bench.py seed --table "$T" --rows 128000 >/dev/null 2>&1
( python3 bench.py watch --table "${T}_mirror" --rows 128000 --timeout 1800 \
    --out "$R/flink_snapshot_p${P}.json" >/dev/null 2>&1 ) &
WATCH=$!
PARALLELISM="$P" ./flink_job_p.sh "$T" "65${P}1-65${P}4" > "$R/flink_snap_p${P}_submit.log" 2>&1
wait $WATCH
python3 -c "
import json
d=json.load(open(\"$R/flink_snapshot_p${P}.json\"))
print(\"SNAP_P${P} complete=%ss first=%ss rows/s=%s\"%(d[\"complete_seconds\"],d[\"first_row_seconds\"],d[\"rows_per_sec_total\"]))
" 2>/dev/null || echo "SNAP_P${P} parse failed"
kubectl -n bigdata-lab exec "$JM" -- /opt/flink/bin/flink list 2>/dev/null | grep flink-cdc | awk "{print \$4}" \
  | while read -r j; do kubectl -n bigdata-lab exec "$JM" -- /opt/flink/bin/flink cancel "$j" >/dev/null 2>&1 || true; done

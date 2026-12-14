#!/usr/bin/env bash
# Remove every benchmark artifact from the cluster and restore the acceptance baseline.
set -euo pipefail
: "${SRC_HOST:?}" "${TGT_HOST:?}" "${SRC_PASS:?}" "${TGT_PASS:?}"

echo "=== 1. cancel bench tasks ==="
for id in $(curl -s "http://127.0.0.1:31380/api/v1/cdc-tasks?pageSize=100" | python3 -c "
import sys, json
for t in json.load(sys.stdin).get('items', []):
    if t['table'].startswith('bench_') and t['phase'] != 'CANCELED':
        print(t['taskId'])
"); do
  curl -s -X POST "http://127.0.0.1:31380/api/v1/cdc-tasks/$id/cancel" -o /dev/null || true
done
sleep 4

echo "=== 2. drop bench tables and claims ==="
MYSQL_PWD="$SRC_PASS" mysql -h "$SRC_HOST" -P "$SRC_PORT" -u "$SRC_USER" -D "$SRC_DB" <<'SQL' 2>/dev/null
DROP TABLE IF EXISTS bench_a_stream, bench_a_snap, bench_b_stream, bench_b_snap;
SQL
MYSQL_PWD="$TGT_PASS" mysql -h "$TGT_HOST" -P "$TGT_PORT" -u "$TGT_USER" -D "$TGT_DB" <<'SQL' 2>/dev/null
DROP TABLE IF EXISTS bench_a_stream_mirror, bench_a_snap_mirror, bench_b_stream_mirror, bench_b_snap_mirror;
DELETE FROM pekko_bootstrap_targets WHERE table_name LIKE 'bench_%';
SQL

echo "=== 3. delete flink bench cluster ==="
kubectl -n bigdata-lab delete -f /tmp/flink-bench/flink-bench.yaml --ignore-not-found >/dev/null 2>&1 || true
sleep 5

echo "=== 4. verify baseline ==="
kubectl -n bigdata-lab get pods | grep -E "pekko-cdc|state-mysql" || true
curl -s "http://127.0.0.1:31380/api/v1/cdc-tasks?pageSize=100" | python3 -c "
import sys, json
rows = [t for t in json.load(sys.stdin).get('items', []) if t['table'].startswith('source_')]
for t in rows:
    print(t['phase'], t['table'], '->', t['targetTable'])
"
echo CLEANUP_DONE

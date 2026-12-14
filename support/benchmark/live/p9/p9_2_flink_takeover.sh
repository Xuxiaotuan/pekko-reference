#!/usr/bin/env bash
# P9-2: takeover, Flink side.
#
# The analogue of deleting the capture pod that holds the lease: force-delete the TaskManager that
# runs the pipeline, then time a row written *after* the kill until it appears in the mirror.
#
# Reported: (a) kill -> row visible, (b) whether the job recovered by itself or needed a resubmit,
# (c) how many rows written during the outage eventually landed (loss check).
set -uo pipefail
source /tmp/flink-bench/env.sh

NS=${NS:-bigdata-lab}
JM=${JM:-deploy/flink-bench-jm}
T=p9_t1
ROWS=2000

SRC() { MYSQL_PWD="$SRC_PASS" mysql -N -B -h "$SRC_HOST" -P "$SRC_PORT" -u "$SRC_USER" -D "$SRC_DB" -e "$1"; }
TGT() { MYSQL_PWD="$TGT_PASS" mysql -N -B -h "$TGT_HOST" -P "$TGT_PORT" -u "$TGT_USER" -D "$TGT_DB" -e "$1"; }
now_ms() { date +%s%3N; }

echo "=== 0. cancel leftover p9 jobs ==="
for j in $(kubectl -n "$NS" exec "$JM" -- curl -s localhost:8081/jobs/overview | python3 -c "
import sys,json
d=json.load(sys.stdin)
print(' '.join(j['jid'] for j in d['jobs'] if 'p9-' in j.get('name','') and j['state'] not in ('CANCELED','FAILED','FINISHED')))
" 2>/dev/null); do
  kubectl -n "$NS" exec "$JM" -- curl -s -X PATCH "localhost:8081/jobs/$j?mode=cancel" >/dev/null 2>&1
  echo "cancelled $j"
done
sleep 5

echo "=== 1. schema + seed ==="
SRC "DROP TABLE IF EXISTS $T" >/dev/null 2>&1
TGT "DROP TABLE IF EXISTS ${T}_mirror" >/dev/null 2>&1
SRC "CREATE TABLE $T (id BIGINT PRIMARY KEY, grp INT NOT NULL, payload VARCHAR(256) NOT NULL, sent_ms BIGINT NOT NULL) ENGINE=InnoDB" || exit 1
TGT "CREATE TABLE ${T}_mirror (id BIGINT PRIMARY KEY, grp INT NOT NULL, payload VARCHAR(256) NOT NULL, sent_ms BIGINT NOT NULL) ENGINE=InnoDB" || exit 1
SRC "INSERT INTO $T SELECT n, n%8, CONCAT('seed-',n), UNIX_TIMESTAMP()*1000 FROM (SELECT a.N + b.N*10 + c.N*100 + d.N*1000 + 1 n FROM (SELECT 0 N UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5 UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) a, (SELECT 0 N UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5 UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) b, (SELECT 0 N UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5 UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) c, (SELECT 0 N UNION SELECT 1) d) x WHERE n <= $ROWS" || exit 1
echo "seeded $ROWS"

echo "=== 2. submit one pipeline ==="
umask 077
sql_tmp=$(mktemp /tmp/flink-bench/p9_takeover.XXXXXX.sql)
trap 'rm -f "$sql_tmp"' EXIT
cat > "$sql_tmp" <<SQL
SET 'execution.runtime-mode' = 'streaming';
SET 'execution.checkpointing.interval' = '3s';
SET 'execution.checkpointing.mode' = 'EXACTLY_ONCE';
SET 'pipeline.name' = 'p9-takeover';
SET 'parallelism.default' = '1';
CREATE TABLE src_${T} (id BIGINT, grp INT, payload STRING, sent_ms BIGINT, PRIMARY KEY (id) NOT ENFORCED) WITH (
  'connector' = 'mysql-cdc', 'hostname' = '${SRC_HOST}', 'port' = '${SRC_PORT}',
  'username' = '${SRC_USER}', 'password' = '${SRC_PASS}',
  'database-name' = '${SRC_DB}', 'table-name' = '${T}',
  'scan.startup.mode' = 'initial', 'scan.incremental.snapshot.enabled' = 'true',
  'server-id' = '7411', 'server-time-zone' = 'Asia/Shanghai');
CREATE TABLE sink_${T} (id BIGINT, grp INT, payload STRING, sent_ms BIGINT, PRIMARY KEY (id) NOT ENFORCED) WITH (
  'connector' = 'jdbc',
  'url' = 'jdbc:mysql://${TGT_HOST}:${TGT_PORT}/${TGT_DB}?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC',
  'username' = '${TGT_USER}', 'password' = '${TGT_PASS}',
  'table-name' = '${T}_mirror',
  'sink.buffer-flush.max-rows' = '1000', 'sink.buffer-flush.interval' = '200ms', 'sink.max-retries' = '3');
EXECUTE STATEMENT SET BEGIN
INSERT INTO sink_${T} SELECT id, grp, payload, sent_ms FROM src_${T};
END;
SQL

remote_sql=$(kubectl -n "$NS" exec -i "$JM" -- bash -c 'umask 077; tmp=$(mktemp /tmp/p9_takeover.XXXXXX.sql); cat > "$tmp"; echo "$tmp"' < "$sql_tmp")
rm -f "$sql_tmp"
nohup bash -c '
  kubectl -n "$1" exec "$2" -- bash -c "trap '\''rm -f \"$3\"'\'' EXIT; /opt/flink/bin/sql-client.sh -f \"$3\"" 2>&1 | \
    sed -E "s/('\''password'\''[[:space:]]*=[[:space:]]*)'\''[^'\'']*'\''/\1'\''<REDACTED>'\''/g"
' _ "$NS" "$JM" "$remote_sql" > /tmp/flink-bench/p9_takeover_submit.log 2>&1 &

deadline=$((SECONDS + 300))
while [ $SECONDS -lt $deadline ]; do
  n=$(TGT "SELECT COUNT(*) FROM ${T}_mirror" 2>/dev/null)
  echo "  t=${SECONDS}s mirror=${n:-0}/$ROWS"
  [ "${n:-0}" -ge "$ROWS" ] && break
  sleep 5
done
[ "${n:-0}" -ge "$ROWS" ] || { echo "FAIL: snapshot did not complete"; exit 1; }

jobid=$(kubectl -n "$NS" exec "$JM" -- curl -s localhost:8081/jobs/overview | python3 -c "
import sys,json
d=json.load(sys.stdin)
js=[j for j in d['jobs'] if 'p9-takeover' in j.get('name','') and j['state'] not in ('CANCELED','FAILED','FINISHED')]
print(js[0]['jid'] if js else '')
" 2>/dev/null)
echo "job=$jobid"

echo "=== 3. pre-kill sanity: a row written now must appear ==="
pre_id=$((900000 + RANDOM % 1000))
SRC "INSERT INTO $T (id,grp,payload,sent_ms) VALUES ($pre_id, 1, 'pre-kill', UNIX_TIMESTAMP()*1000)"
t0=$(now_ms)
while [ $(( $(now_ms) - t0 )) -lt 60000 ]; do
  c=$(TGT "SELECT COUNT(*) FROM ${T}_mirror WHERE id=$pre_id" 2>/dev/null)
  [ "${c:-0}" -ge 1 ] && break
  sleep 0.2
done
pre_ms=$(( $(now_ms) - t0 ))
[ "${c:-0}" -ge 1 ] || { echo "FAIL: pre-kill row never landed (stream already broken)"; exit 1; }
echo "pre-kill row visible in ${pre_ms} ms"

echo "=== 4. find the TaskManager running the pipeline and SIGKILL it ==="
# The source vertex is hosted on exactly one TM; pick the TM pod that reports a running task.
# The victim must be the TM that actually runs this pipeline. Killing an idle TM measures nothing:
# the first version picked `head -1`, killed a TaskManager holding no task, and "measured" a 1,047 ms
# takeover that was really just normal replication latency.
#
# Flink 1.20's REST API no longer exposes `/vertices/:vid/subtasks`, so the host is resolved from the
# TaskManager logs: the TM that deployed this pipeline is the one whose log names the source table.
tm=""
for pod in $(kubectl -n "$NS" get pods -l app=flink-bench-tm -o name | cut -d/ -f2); do
  hits=$(kubectl -n "$NS" logs "$pod" --tail=400 2>/dev/null | grep -c "$T" || true)
  echo "  candidate $pod: log hits for $T = $hits"
  if [ "${hits:-0}" -gt 0 ]; then tm="$pod"; fi
done
[ -n "$tm" ] || { echo "FAIL: no TaskManager log mentions $T; cannot pick a victim"; exit 1; }
echo "victim TM: $tm"
kill_ms=$(now_ms)
kubectl -n "$NS" delete pod "$tm" --grace-period=0 --force >/dev/null 2>&1
echo "killed at t=0"

# The marker is written 400 ms after the kill, matching the Pekko measurement's definition.
sleep 0.4
marker=$((910000 + RANDOM % 1000))
SRC "INSERT INTO $T (id,grp,payload,sent_ms) VALUES ($marker, 2, 'post-kill', UNIX_TIMESTAMP()*1000)"
write_ms=$(now_ms)
echo "marker $marker written at +$(( write_ms - kill_ms )) ms"

echo "=== 5. poll until the marker lands (max 180 s) ==="
while [ $(( $(now_ms) - write_ms )) -lt 180000 ]; do
  c=$(TGT "SELECT COUNT(*) FROM ${T}_mirror WHERE id=$marker" 2>/dev/null)
  if [ "${c:-0}" -ge 1 ]; then
    vis_ms=$(now_ms)
    echo "RESULT kill_to_row_ms=$(( vis_ms - kill_ms )) write_to_row_ms=$(( vis_ms - write_ms ))"
    break
  fi
  sleep 0.2
done
if [ "${c:-0}" -lt 1 ]; then
  echo "RESULT kill_to_row_ms=TIMEOUT write_to_row_ms=TIMEOUT"
fi

echo "=== 6. job state / restarts ==="
kubectl -n "$NS" exec "$JM" -- curl -s "localhost:8081/jobs/$jobid" 2>/dev/null | python3 -c "
import sys,json
try:
  d=json.load(sys.stdin)
  print('state', d.get('state'), 'restarts', d.get('restarts'))
except Exception as e:
  print('job gone:', e)
" 2>/dev/null
kubectl -n "$NS" exec "$JM" -- curl -s localhost:8081/overview 2>/dev/null | python3 -c "
import sys,json
d=json.load(sys.stdin)
print('jobs-running',d['jobs-running'],'failed',d['jobs-failed'],'cancelled',d['jobs-cancelled'],'tm',d['taskmanagers'])
" 2>/dev/null

echo "=== 7. loss check: rows written during the outage ==="
sleep 10
src_n=$(SRC "SELECT COUNT(*) FROM $T")
tgt_n=$(TGT "SELECT COUNT(*) FROM ${T}_mirror")
echo "source=$src_n target=$tgt_n"

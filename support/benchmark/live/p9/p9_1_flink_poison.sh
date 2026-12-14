#!/usr/bin/env bash
# P9-1: poison-DDL blast radius, Flink side.
#
# The claim under test: one table's incompatible DDL takes down every other table in the same job
# ("fate sharing"). The paper's Pekko side measured 5/5 healthy tables unaffected. This script puts
# six tables into a *single* Flink SQL job (six INSERT pipelines, one job graph) and injects
# `ALTER TABLE p9_p1 DROP COLUMN payload` while the other five keep receiving writes.
#
# What it reports: job restart count, the poisoned table's state, and whether the healthy five kept
# landing rows in their mirrors.
set -uo pipefail
source /tmp/flink-bench/env.sh

NS=${NS:-bigdata-lab}
JM=${JM:-deploy/flink-bench-jm}
TABLES="p9_p1 p9_p2 p9_p3 p9_p4 p9_p5 p9_p6"

SRC() { MYSQL_PWD="$SRC_PASS" mysql -N -B -h "$SRC_HOST" -P "$SRC_PORT" -u "$SRC_USER" -D "$SRC_DB" -e "$1"; }
TGT() { MYSQL_PWD="$TGT_PASS" mysql -N -B -h "$TGT_HOST" -P "$TGT_PORT" -u "$TGT_USER" -D "$TGT_DB" -e "$1"; }

echo "=== 0. cancel any leftover p9 jobs ==="
# A detached SQL client leaves its job running. Two jobs on the same tables produce interleaved
# writes and a poisoned pipeline that "recovers" because the other job is doing the work.
for j in $(kubectl -n "$NS" exec "$JM" -- curl -s localhost:8081/jobs/overview | python3 -c "
import sys,json
d=json.load(sys.stdin)
print(' '.join(j['jid'] for j in d['jobs'] if 'p9-' in j.get('name','') and j['state'] not in ('CANCELED','FAILED','FINISHED')))
" 2>/dev/null); do
  kubectl -n "$NS" exec "$JM" -- curl -s -X PATCH "localhost:8081/jobs/$j?mode=cancel" >/dev/null 2>&1
  echo "cancelled $j"
done
sleep 5

echo "=== 1. schema ==="
for t in $TABLES; do
  SRC "DROP TABLE IF EXISTS $t" >/dev/null 2>&1
  TGT "DROP TABLE IF EXISTS ${t}_mirror" >/dev/null 2>&1
  # Mirror declares payload NOT NULL: dropping the column on the source makes every insert fail.
  SRC "CREATE TABLE $t (id BIGINT PRIMARY KEY, grp INT NOT NULL, payload VARCHAR(256) NOT NULL, sent_ms BIGINT NOT NULL) ENGINE=InnoDB" || exit 1
  TGT "CREATE TABLE ${t}_mirror (id BIGINT PRIMARY KEY, grp INT NOT NULL, payload VARCHAR(256) NOT NULL, sent_ms BIGINT NOT NULL) ENGINE=InnoDB" || exit 1
done
echo "created ${TABLES}"

echo "=== 2. seed 200 rows/table ==="
for t in $TABLES; do
  SRC "INSERT INTO $t SELECT n, n%8, CONCAT('seed-',n), UNIX_TIMESTAMP()*1000 FROM (SELECT a.N + b.N*10 + c.N*100 + 1 n FROM (SELECT 0 N UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5 UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) a, (SELECT 0 N UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5 UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) b, (SELECT 0 N UNION SELECT 1) c) x WHERE n <= 200" || exit 1
done
echo "seeded"

echo "=== 3. submit one job with six pipelines ==="
umask 077
sql_tmp=$(mktemp /tmp/flink-bench/p9_poison.XXXXXX.sql)
trap 'rm -f "$sql_tmp"' EXIT
cat > "$sql_tmp" <<SQL
SET 'execution.runtime-mode' = 'streaming';
SET 'execution.checkpointing.interval' = '3s';
SET 'execution.checkpointing.mode' = 'EXACTLY_ONCE';
SET 'pipeline.name' = 'p9-poison-multitable';
SET 'parallelism.default' = '1';
SQL
sid=7310
for t in $TABLES; do
sid=$((sid + 10))
cat >> "$sql_tmp" <<SQL
CREATE TABLE src_${t} (id BIGINT, grp INT, payload STRING, sent_ms BIGINT, PRIMARY KEY (id) NOT ENFORCED) WITH (
  'connector' = 'mysql-cdc', 'hostname' = '${SRC_HOST}', 'port' = '${SRC_PORT}',
  'username' = '${SRC_USER}', 'password' = '${SRC_PASS}',
  'database-name' = '${SRC_DB}', 'table-name' = '${t}',
  'scan.startup.mode' = 'initial', 'scan.incremental.snapshot.enabled' = 'true',
  'server-id' = '${sid}', 'server-time-zone' = 'Asia/Shanghai');
CREATE TABLE sink_${t} (id BIGINT, grp INT, payload STRING, sent_ms BIGINT, PRIMARY KEY (id) NOT ENFORCED) WITH (
  'connector' = 'jdbc',
  'url' = 'jdbc:mysql://${TGT_HOST}:${TGT_PORT}/${TGT_DB}?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC',
  'username' = '${TGT_USER}', 'password' = '${TGT_PASS}',
  'table-name' = '${t}_mirror',
  'sink.buffer-flush.max-rows' = '1000', 'sink.buffer-flush.interval' = '200ms', 'sink.max-retries' = '3');
SQL
done
# `EXECUTE STATEMENT SET` is the only way SQL assembles several pipelines into ONE job graph.
# Six separate INSERT statements become six jobs, each with its own source and failover domain, which
# is not the "one Flink job holding many tables" that the fate-sharing claim is about.
{
  # No semicolon after BEGIN: the client splits on ";" and would hand the parser an empty body.
  echo "EXECUTE STATEMENT SET BEGIN"
  for t in $TABLES; do echo "INSERT INTO sink_${t} SELECT id, grp, payload, sent_ms FROM src_${t};"; done
  echo "END;"
} >> "$sql_tmp"

remote_sql=$(kubectl -n "$NS" exec -i "$JM" -- bash -c 'umask 077; tmp=$(mktemp /tmp/p9_poison.XXXXXX.sql); cat > "$tmp"; echo "$tmp"' < "$sql_tmp")
rm -f "$sql_tmp"
nohup bash -c '
  kubectl -n "$1" exec "$2" -- bash -c "trap '\''rm -f \"$3\"'\'' EXIT; /opt/flink/bin/sql-client.sh -f \"$3\"" 2>&1 | \
    sed -E "s/('\''password'\''[[:space:]]*=[[:space:]]*)'\''[^'\'']*'\''/\1'\''<REDACTED>'\''/g"
' _ "$NS" "$JM" "$remote_sql" > /tmp/flink-bench/p9_poison_submit.log 2>&1 &
echo "submit pid $!"

echo "=== 4. wait for all six mirrors to receive 200 rows ==="
deadline=$((SECONDS + 300))
while [ $SECONDS -lt $deadline ]; do
  ok=0
  for t in $TABLES; do
    n=$(TGT "SELECT COUNT(*) FROM ${t}_mirror" 2>/dev/null)
    [ "${n:-0}" -ge 200 ] && ok=$((ok+1))
  done
  echo "  t=${SECONDS}s mirrors_ready=$ok/6"
  [ "$ok" -eq 6 ] && break
  sleep 10
done
[ "$ok" -eq 6 ] || { echo "FAIL: not all six tables synced"; exit 1; }

jobid=$(kubectl -n "$NS" exec "$JM" -- curl -s localhost:8081/jobs/overview | python3 -c "
import sys,json
d=json.load(sys.stdin)
js=[j for j in d['jobs'] if 'p9-poison' in j.get('name','') and j['state'] not in ('CANCELED','FAILED','FINISHED')]
print(js[0]['jid'] if js else '')
" 2>/dev/null)
echo "job=$jobid"

echo "=== 5. steady write to the five healthy tables, then poison p9_p1 ==="
# The poisoned table must ALSO keep receiving writes. A pipeline whose source is idle never reads
# anything, so it cannot fail: the first version of this script poisoned `p9_p1`, wrote only to the
# healthy five, and "proved" isolation that had never been exercised.
( for i in $(seq 1 100); do
    for t in p9_p1 p9_p2 p9_p3 p9_p4 p9_p5 p9_p6; do
      if [ "$t" = "p9_p1" ] && [ "$i" -ge 7 ]; then
        # after the DDL, the row no longer has a `payload`; the mirror still declares it NOT NULL
        SRC "INSERT INTO $t (id,grp,sent_ms) VALUES (1000+$i, $i%8, UNIX_TIMESTAMP()*1000) ON DUPLICATE KEY UPDATE grp=VALUES(grp), sent_ms=VALUES(sent_ms)" >/dev/null 2>&1
      else
        SRC "INSERT INTO $t (id,grp,payload,sent_ms) VALUES (1000+$i, $i%8, 'live-$i', UNIX_TIMESTAMP()*1000) ON DUPLICATE KEY UPDATE grp=VALUES(grp), payload=VALUES(payload), sent_ms=VALUES(sent_ms)" >/dev/null 2>&1
      fi
    done
    sleep 1
  done ) &
writer=$!

sleep 5
COLUMN_PRESENT=$(SRC "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='$SRC_DB' AND table_name='p9_p1' AND column_name='payload'")
echo "poisoning at t=0 (payload column present=$COLUMN_PRESENT)"
poison_ms=$(date +%s%3N)
SRC "ALTER TABLE p9_p1 DROP COLUMN payload" && echo "DDL applied"

echo "=== 6. observe 90s ==="
for i in $(seq 1 9); do
  sleep 10
  status=$(kubectl -n "$NS" exec "$JM" -- curl -s "localhost:8081/jobs/$jobid" | python3 -c "
import sys,json
try:
  d=json.load(sys.stdin); print(d.get('state'), d.get('last-modification'))
except Exception: print('GONE','')
" 2>/dev/null)
  counts=""
  for t in p9_p2 p9_p3 p9_p4 p9_p5 p9_p6; do
    n=$(TGT "SELECT COUNT(*) FROM ${t}_mirror" 2>/dev/null)
    counts="$counts $t=${n:-ERR}"
  done
  p1=$(TGT "SELECT COUNT(*) FROM p9_p1_mirror" 2>/dev/null)
  vtx=$(kubectl -n "$NS" exec "$JM" -- curl -s "localhost:8081/jobs/$jobid" | python3 -c "
import sys,json
try:
  d=json.load(sys.stdin)
  st={}
  for v in d.get('vertices',[]):
    st[v.get('status')] = st.get(v.get('status'),0)+1
  print(','.join(f'{k}={v}' for k,v in sorted(st.items())))
except Exception: print('N/A')
" 2>/dev/null)
  echo "t=+$((i*10))s job=$status vertices[$vtx] p1=${p1:-ERR} healthy:$counts"
done
wait $writer 2>/dev/null

echo "=== 7. exceptions ==="
kubectl -n "$NS" exec "$JM" -- curl -s "localhost:8081/jobs/$jobid/exceptions" 2>/dev/null \
  | python3 -c "
import sys,json
raw=sys.stdin.read()
try: d=json.loads(raw)
except Exception:
    print('unparseable:', raw[:200]); raise SystemExit
hist=(d.get('exceptionHistory') or {}).get('entries') or []
print('history entries:', len(hist))
for e in hist[:3]:
    st=(e.get('stacktrace') or e.get('exceptionStacktrace') or '')
    root=[l for l in st.splitlines() if 'Caused by' in l][-1:] or st.splitlines()[:1]
    print('-', e.get('exceptionName'), '::', (root[0] if root else '')[:200])
root_now=d.get('root-exception')
if root_now:
    print('current root:', str(root_now).splitlines()[0][:200])
" 2>/dev/null

echo "=== 8. restart count ==="
kubectl -n "$NS" exec "$JM" -- curl -s localhost:8081/jobs/overview | python3 -c "
import sys,json
d=json.load(sys.stdin)
for j in d['jobs']:
    if 'p9-poison' in j.get('name',''):
        print('job', j['jid'], 'restarts', j.get('restarts'), 'state', j['state'])
"
echo "POISON_DONE poison_at_ms=$poison_ms"

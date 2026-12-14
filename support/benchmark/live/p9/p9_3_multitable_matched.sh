#!/usr/bin/env bash
# P9-3: matched multi-table snapshot, both engines, same footprint.
#
# The deployed worker config is `snapshot-steps = 2` / `tail-steps = 2` with two worker pods, so this
# deployment carries at most FOUR concurrent tables. Measuring at N=4 keeps both arms on their shipped
# configuration instead of tuning one side to look better; the paper's N=6 needed 16+16 steps.
#
# Load: 4 tables x 20,000 rows already present in the source, then time "register + snapshot until the
# four target mirrors are complete". That is a multi-table snapshot, not a steady-state throughput test.
set -uo pipefail

# Two instances of this script on the same tables destroy each other's measurement: the second one
# re-creates the mirror tables while the first is counting them, so rows appear to vanish. Refuse to
# run concurrently instead of producing a confident wrong number.
LOCK=/tmp/flink-bench/.p9_3.lock
exec 9>"$LOCK"
if ! flock -n 9; then
  echo "FAIL: another p9_3 instance holds $LOCK"
  exit 1
fi

source /tmp/flink-bench/env.sh

NS=${NS:-bigdata-lab}
JM=${JM:-deploy/flink-bench-jm}
N=${N:-4}
ROWS=${ROWS:-20000}
# Distinct table names per arm. Reusing a name after DROP/CREATE trips two guards that are documented
# limitations rather than bugs: `target_owner_conflict` (an orphaned `pekko_bootstrap_targets` row) and
# `SCHEMA_EVOLUTION_REJECTED: SOURCE_TABLE_DROPPED_OR_TRUNCATED`. A benchmark must not measure those
# guards; it must avoid them.
TAG=$(date +%H%M%S)
PREFIX_F=p9f_$TAG
PREFIX_P=p9p_$TAG

SRC() { MYSQL_PWD="$SRC_PASS" mysql -N -B -h "$SRC_HOST" -P "$SRC_PORT" -u "$SRC_USER" -D "$SRC_DB" -e "$1" 2>/dev/null; }
TGT() { MYSQL_PWD="$TGT_PASS" mysql -N -B -h "$TGT_HOST" -P "$TGT_PORT" -u "$TGT_USER" -D "$TGT_DB" -e "$1" 2>/dev/null; }
now_ms() { date +%s%3N; }

seed() {
  local PREFIX="$1"
  for i in $(seq 1 "$N"); do
    SRC "DROP TABLE IF EXISTS ${PREFIX}_$i"
    TGT "DROP TABLE IF EXISTS ${PREFIX}_${i}_mirror"
    SRC "CREATE TABLE ${PREFIX}_$i (id BIGINT PRIMARY KEY, grp INT NOT NULL, payload VARCHAR(256) NOT NULL, sent_ms BIGINT NOT NULL) ENGINE=InnoDB"
    TGT "CREATE TABLE ${PREFIX}_${i}_mirror (id BIGINT PRIMARY KEY, grp INT NOT NULL, payload VARCHAR(256) NOT NULL, sent_ms BIGINT NOT NULL) ENGINE=InnoDB"
    SRC "INSERT INTO ${PREFIX}_$i (id,grp,payload,sent_ms) SELECT n, n%16, CONCAT('p9-',n), UNIX_TIMESTAMP()*1000 FROM (SELECT a.N + b.N*10 + c.N*100 + d.N*1000 + e.N*10000 + 1 n FROM (SELECT 0 N UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5 UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) a, (SELECT 0 N UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5 UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) b, (SELECT 0 N UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5 UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) c, (SELECT 0 N UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5 UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) d, (SELECT 0 N UNION SELECT 1 UNION SELECT 2) e) x WHERE n <= $ROWS"
  done
  echo "seeded $N tables x $ROWS"
}

mirrors_done() {
  local PREFIX="$1"
  # One round trip instead of four: the target MySQL has a single CPU and is serving the snapshot too.
  # Each arm must be its own scalar subquery wrapped in SUM(ok): `SELECT COUNT(*) >= N` is not a valid
  # expression on its own, and the first version of this helper silently returned 0 for every poll.
  local q=""
  for i in $(seq 1 "$N"); do
    [ -n "$q" ] && q="$q UNION ALL "
    q="$q SELECT (SELECT COUNT(*) FROM ${PREFIX}_${i}_mirror) >= $ROWS AS ok"
  done
  TGT "SELECT COALESCE(SUM(ok),0) FROM ($q) s" 2>/dev/null || echo 0
}

cancel_flink() {
  for j in $(kubectl -n "$NS" exec "$JM" -- curl -s localhost:8081/jobs/overview | python3 -c "
import sys,json
d=json.load(sys.stdin)
print(' '.join(j['jid'] for j in d['jobs'] if 'p9' in j.get('name','') and j['state'] not in ('CANCELED','FAILED','FINISHED')))
" 2>/dev/null); do
    kubectl -n "$NS" exec "$JM" -- curl -s -X PATCH "localhost:8081/jobs/$j?mode=cancel" >/dev/null 2>&1
  done
  sleep 5
}

# ---------------------------------------------------------------- arm B: Flink
echo "=== ARM B: Flink CDC, $N tables in one job (prefix $PREFIX_F) ==="
cancel_flink
seed "$PREFIX_F"

umask 077
sql_tmp=$(mktemp /tmp/flink-bench/p9_multi.XXXXXX.sql)
trap 'rm -f "$sql_tmp"' EXIT
cat > "$sql_tmp" <<SQL
SET 'execution.runtime-mode' = 'streaming';
SET 'execution.checkpointing.interval' = '3s';
SET 'execution.checkpointing.mode' = 'EXACTLY_ONCE';
SET 'pipeline.name' = 'p9-multitable';
SET 'parallelism.default' = '1';
SQL
sid=7510
for i in $(seq 1 "$N"); do
sid=$((sid + 10))
cat >> "$sql_tmp" <<SQL
CREATE TABLE src_${PREFIX_F}_${i} (id BIGINT, grp INT, payload STRING, sent_ms BIGINT, PRIMARY KEY (id) NOT ENFORCED) WITH (
  'connector' = 'mysql-cdc', 'hostname' = '${SRC_HOST}', 'port' = '${SRC_PORT}',
  'username' = '${SRC_USER}', 'password' = '${SRC_PASS}',
  'database-name' = '${SRC_DB}', 'table-name' = '${PREFIX_F}_${i}',
  'scan.startup.mode' = 'initial', 'scan.incremental.snapshot.enabled' = 'true',
  'server-id' = '${sid}', 'server-time-zone' = 'Asia/Shanghai');
CREATE TABLE sink_${PREFIX_F}_${i} (id BIGINT, grp INT, payload STRING, sent_ms BIGINT, PRIMARY KEY (id) NOT ENFORCED) WITH (
  'connector' = 'jdbc',
  'url' = 'jdbc:mysql://${TGT_HOST}:${TGT_PORT}/${TGT_DB}?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC',
  'username' = '${TGT_USER}', 'password' = '${TGT_PASS}',
  'table-name' = '${PREFIX_F}_${i}_mirror',
  'sink.buffer-flush.max-rows' = '1000', 'sink.buffer-flush.interval' = '200ms', 'sink.max-retries' = '3');
SQL
done
{
  echo "EXECUTE STATEMENT SET BEGIN"
  for i in $(seq 1 "$N"); do echo "INSERT INTO sink_${PREFIX_F}_${i} SELECT id, grp, payload, sent_ms FROM src_${PREFIX_F}_${i};"; done
  echo "END;"
} >> "$sql_tmp"

remote_sql=$(kubectl -n "$NS" exec -i "$JM" -- bash -c 'umask 077; tmp=$(mktemp /tmp/p9_multi.XXXXXX.sql); cat > "$tmp"; echo "$tmp"' < "$sql_tmp")
rm -f "$sql_tmp"
t0=$(now_ms)
setsid nohup bash -c '
  kubectl -n "$1" exec "$2" -- bash -c "trap '\''rm -f \"$3\"'\'' EXIT; /opt/flink/bin/sql-client.sh -f \"$3\"" 2>&1 | \
    sed -E "s/('\''password'\''[[:space:]]*=[[:space:]]*)'\''[^'\'']*'\''/\1'\''<REDACTED>'\''/g"
' _ "$NS" "$JM" "$remote_sql" > /tmp/flink-bench/p9_multi_submit.log 2>&1 < /dev/null &
for s in $(seq 1 60); do
  sleep 2
  ok=$(mirrors_done "$PREFIX_F")
  echo "  flink t=$(( ($(now_ms) - t0) / 1000 ))s mirrors=$ok/$N"
  [ "$ok" -eq "$N" ] && break
done
flink_ms=$(( $(now_ms) - t0 ))
echo "ARM_B n=$N rows=$ROWS complete=${ok}/$N elapsed_ms=$flink_ms"
cancel_flink

# ---------------------------------------------------------------- arm A: Pekko
echo "=== ARM A: Pekko CDC, $N tables, batch register (prefix $PREFIX_P) ==="
seed "$PREFIX_P"
python3 - "$N" <<'PY'
import json, os, subprocess, sys
n = int(sys.argv[1])
base = os.environ.get("CDC_API", "http://127.0.0.1:31380")
gen = "p9m-gen-%d" % os.getpid()
body = json.dumps({"captureId": "primary", "generation": gen, "tablePattern": "^p9[a-z]_[0-9]+$", "targetSuffix": "_mirror"})
out = subprocess.run(["curl", "-s", "-m", "30", "-X", "POST", base + "/api/v1/cdc-tasks/batch",
                      "-H", "Content-Type: application/json", "-d", body], capture_output=True, text=True).stdout
print("register:", out[:200])
PY
t0=$(now_ms)
for s in $(seq 1 90); do
  sleep 2
  ok=$(mirrors_done "$PREFIX_P")
  [ $((s % 5)) -eq 0 ] && echo "  pekko t=$(( ($(now_ms) - t0) / 1000 ))s mirrors=$ok/$N"
  [ "$ok" -eq "$N" ] && break
done
pekko_ms=$(( $(now_ms) - t0 ))
echo "ARM_A n=$N rows=$ROWS complete=${ok}/$N elapsed_ms=$pekko_ms"

echo "P9_MULTI n=$N rows_per_table=$ROWS flink_ms=$flink_ms pekko_ms=$pekko_ms"

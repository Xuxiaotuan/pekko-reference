#!/usr/bin/env bash
# P9-1b: poison-DDL blast radius, Flink side, three repetitions, 60 s observation each.
#
# Why a second script
# -------------------
# `p9_1_flink_poison.sh` proves the mechanism but is unusable for repetition: it polls six mirror counts and
# four Flink REST endpoints per 10 s tick, and every `kubectl exec` is a slow round trip, so one repetition
# takes over ten minutes and the writer subshell keeps the script alive long after the observation window.
#
# This version measures the same three things with one REST read and two SQL counts per 10 s tick, and it
# never waits on a background writer:
#
#   1. healthy-table progress  — sum of the five healthy mirrors, sampled at t=0 and t=60 s
#   2. job health              — Flink job state + vertex states at each tick
#   3. poisoned table          — its mirror count, which must plateau
#
# The claim under test is *data-flow* fate sharing: with one job holding six pipelines and
# `failover-strategy: region`, dropping a column on one source table must not stop the other five writing.
#
# Usage: p9_1b_flink_poison_reps.sh [reps]     Output: results/p9rep1b/
set -uo pipefail
source /tmp/flink-bench/env.sh

NS=${NS:-bigdata-lab}
JM=${JM:-deploy/flink-bench-jm}
REPS=${1:-3}
TABLES="p9q_p1 p9q_p2 p9q_p3 p9q_p4 p9q_p5 p9q_p6"
OUT=results/p9rep1b
mkdir -p "$OUT"

SRC() { MYSQL_PWD="$SRC_PASS" mysql -N -B -h "$SRC_HOST" -P "$SRC_PORT" -u "$SRC_USER" -D "$SRC_DB" -e "$1" 2>/dev/null; }
TGT() { MYSQL_PWD="$TGT_PASS" mysql -N -B -h "$TGT_HOST" -P "$TGT_PORT" -u "$TGT_USER" -D "$TGT_DB" -e "$1" 2>/dev/null; }
API() { kubectl -n "$NS" exec "$JM" -- curl -s -m 8 "$@"; }

cancel_jobs() {
  for j in $(API localhost:8081/jobs/overview 2>/dev/null | python3 -c '
import json,sys
try: d=json.load(sys.stdin)
except Exception: d={}
print(" ".join(j["jid"] for j in d.get("jobs",[]) if j.get("state") not in ("CANCELED","FAILED","FINISHED")))
' 2>/dev/null); do
    API -X PATCH "localhost:8081/jobs/$j?mode=cancel" >/dev/null 2>&1
  done
  sleep 4
}

healthy_sum() {
  local t sum=0 n
  for t in p9q_p2 p9q_p3 p9q_p4 p9q_p5 p9q_p6; do
    n=$(TGT "SELECT COUNT(*) FROM ${t}_mirror")
    sum=$((sum + ${n:-0}))
  done
  echo "$sum"
}

for rep in $(seq 1 "$REPS"); do
  log="$OUT/rep${rep}.log"
  : >"$log"
  echo "########## poison rep $rep/$REPS ##########" | tee -a "$log"

  cancel_jobs

  for t in $TABLES; do
    SRC "DROP TABLE IF EXISTS $t" >/dev/null 2>&1
    TGT "DROP TABLE IF EXISTS ${t}_mirror" >/dev/null 2>&1
    SRC "CREATE TABLE $t (id BIGINT PRIMARY KEY, grp INT NOT NULL, payload VARCHAR(256) NOT NULL, sent_ms BIGINT NOT NULL) ENGINE=InnoDB" >/dev/null 2>&1
    TGT "CREATE TABLE ${t}_mirror (id BIGINT PRIMARY KEY, grp INT NOT NULL, payload VARCHAR(256) NOT NULL, sent_ms BIGINT NOT NULL) ENGINE=InnoDB" >/dev/null 2>&1
    SRC "INSERT INTO $t SELECT n, n%8, CONCAT('seed-',n), 1 FROM (SELECT @r:=@r+1 n FROM information_schema.columns a,(SELECT @r:=0) x LIMIT 400) y" >/dev/null 2>&1
  done
  echo "schema+seed ok" | tee -a "$log"

  umask 077
  sql=$(mktemp /tmp/flink-bench/p9q_poison.XXXXXX.sql)
  {
    echo "SET 'execution.runtime-mode' = 'streaming';"
    echo "SET 'execution.checkpointing.interval' = '3s';"
    echo "SET 'pipeline.name' = 'p9q-poison';"
    echo "SET 'parallelism.default' = '1';"
  } >"$sql"
  sid=7410
  for t in $TABLES; do
    sid=$((sid + 10))
    cat >>"$sql" <<SQL
CREATE TABLE src_${t} (id BIGINT, grp INT, payload STRING, sent_ms BIGINT, PRIMARY KEY (id) NOT ENFORCED) WITH (
  'connector'='mysql-cdc','hostname'='${SRC_HOST}','port'='${SRC_PORT}','username'='${SRC_USER}',
  'password'='${SRC_PASS}','database-name'='${SRC_DB}','table-name'='${t}',
  'scan.startup.mode'='initial','scan.incremental.snapshot.enabled'='true','server-id'='${sid}');
CREATE TABLE sink_${t} (id BIGINT, grp INT, payload STRING, sent_ms BIGINT, PRIMARY KEY (id) NOT ENFORCED) WITH (
  'connector'='jdbc','url'='jdbc:mysql://${TGT_HOST}:${TGT_PORT}/${TGT_DB}?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC',
  'username'='${TGT_USER}','password'='${TGT_PASS}','table-name'='${t}_mirror',
  'sink.buffer-flush.max-rows'='1000','sink.buffer-flush.interval'='200ms','sink.max-retries'='3');
SQL
  done
  {
    echo "EXECUTE STATEMENT SET BEGIN"
    for t in $TABLES; do echo "INSERT INTO sink_${t} SELECT id, grp, payload, sent_ms FROM src_${t};"; done
    echo "END;"
  } >>"$sql"

  remote_sql=$(kubectl -n "$NS" exec -i "$JM" -- bash -c 'umask 077; tmp=$(mktemp /tmp/p9q_poison.XXXXXX.sql); cat > "$tmp"; echo "$tmp"' <"$sql")
  rm -f "$sql"
  ( kubectl -n "$NS" exec "$JM" -- bash -c "trap 'rm -f \"$remote_sql\"' EXIT; /opt/flink/bin/sql-client.sh -f \"$remote_sql\"" 2>&1 | \
      sed -E "s/('password'[[:space:]]*=[[:space:]]*)'[^']*'/\1'<REDACTED>'/g" >"$OUT/rep${rep}.submit.log" ) &
  submit=$!

  # Wait for all six mirrors to reach the seeded count.
  ready=0
  for _ in $(seq 1 40); do
    ready=0
    for t in $TABLES; do
      n=$(TGT "SELECT COUNT(*) FROM ${t}_mirror")
      [ "${n:-0}" -ge 400 ] && ready=$((ready + 1))
    done
    [ "$ready" -eq 6 ] && break
    sleep 5
  done
  echo "mirrors_ready=$ready/6" | tee -a "$log"
  [ "$ready" -eq 6 ] || { echo "FAIL: not all synced" | tee -a "$log"; kill "$submit" 2>/dev/null; continue; }

  jobid=$(API localhost:8081/jobs/overview | python3 -c '
import json,sys
d=json.load(sys.stdin)
js=[j for j in d["jobs"] if "p9q-poison" in j.get("name","") and j["state"] not in ("CANCELED","FAILED","FINISHED")]
print(js[0]["jid"] if js else "")
' 2>/dev/null)
  echo "job=$jobid" | tee -a "$log"

  h0=$(healthy_sum)
  p0=$(TGT "SELECT COUNT(*) FROM p9q_p1_mirror")
  echo "t=0 healthy_sum=$h0 poisoned=$p0" | tee -a "$log"

  SRC "ALTER TABLE p9q_p1 DROP COLUMN payload" >/dev/null 2>&1 && echo "ddl applied" | tee -a "$log"

  # One background write loop; never waited on, so a slow insert cannot stall the measurement.
  (
    for i in $(seq 1 70); do
      for t in p9q_p1 p9q_p2 p9q_p3 p9q_p4 p9q_p5 p9q_p6; do
        if [ "$t" = "p9q_p1" ]; then
          SRC "INSERT INTO $t (id,grp,sent_ms) VALUES (9000+$i,$i%8,1) ON DUPLICATE KEY UPDATE grp=VALUES(grp)" >/dev/null 2>&1
        else
          SRC "INSERT INTO $t (id,grp,payload,sent_ms) VALUES (9000+$i,$i%8,'live-$i',1) ON DUPLICATE KEY UPDATE grp=VALUES(grp),payload=VALUES(payload)" >/dev/null 2>&1
        fi
      done
      sleep 1
    done
  ) >/dev/null 2>&1 &

  for i in $(seq 1 6); do
    sleep 10
    state=$(API "localhost:8081/jobs/$jobid" | python3 -c '
import json,sys
try:
  d=json.load(sys.stdin); print(d.get("state","GONE"))
except Exception: print("GONE")
' 2>/dev/null)
    vtx=$(API "localhost:8081/jobs/$jobid" | python3 -c '
import json,sys
try:
  d=json.load(sys.stdin); s={}
  for v in d.get("vertices",[]):
    k=v.get("status","?"); s[k]=s.get(k,0)+1
  print(",".join(f"{k}={v}" for k,v in sorted(s.items())))
except Exception: print("N/A")
' 2>/dev/null)
    hs=$(healthy_sum)
    pp=$(TGT "SELECT COUNT(*) FROM p9q_p1_mirror")
    echo "t=+$((i*10))s job=$state vertices[$vtx] healthy_sum_delta=$((hs - h0)) poisoned=$pp" | tee -a "$log"
  done

  exc=$(API "localhost:8081/jobs/$jobid/exceptions" | python3 -c '
import json,sys
raw=sys.stdin.read()
try: d=json.loads(raw)
except Exception:
  print("unparseable"); raise SystemExit
h=(d.get("exceptionHistory") or {}).get("entries") or []
print("exception_history", len(h))
' 2>/dev/null)
  echo "$exc" | tee -a "$log"

  restarts=$(API localhost:8081/jobs/overview | python3 -c '
import json,sys
d=json.load(sys.stdin)
for j in d["jobs"]:
  if "p9q-poison" in j.get("name",""):
    print(j.get("jid"), "restarts", j.get("restarts"), "state", j["state"])
' 2>/dev/null)
  echo "$restarts" | tee -a "$log"

  cancel_jobs
  kill "$submit" 2>/dev/null
  echo "rep $rep done" | tee -a "$log"
done

echo "P9REP1B_DONE reps=$REPS"

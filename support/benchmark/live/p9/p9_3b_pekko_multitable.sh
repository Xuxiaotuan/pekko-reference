#!/usr/bin/env bash
# P9-3a: Pekko arm only, precisely timed. The combined script measured both arms but the registrar
# pattern was too strict for the generated names, so the Pekko arm silently created no tasks and the
# wall clock was meaningless. This one seeds a fresh prefix, registers with the exact pattern, and
# times registration -> all mirrors complete.
set -uo pipefail
source /tmp/flink-bench/env.sh

N=${N:-4}
ROWS=${ROWS:-20000}
TAG=$(date +%H%M%S)
P=p9k_$TAG

SRC() { MYSQL_PWD="$SRC_PASS" mysql -N -B -h "$SRC_HOST" -P "$SRC_PORT" -u "$SRC_USER" -D "$SRC_DB" -e "$1" 2>/dev/null; }
TGT() { MYSQL_PWD="$TGT_PASS" mysql -N -B -h "$TGT_HOST" -P "$TGT_PORT" -u "$TGT_USER" -D "$TGT_DB" -e "$1" 2>/dev/null; }
now_ms() { date +%s%3N; }

echo "=== seed prefix $P ==="
for i in $(seq 1 "$N"); do
  SRC "CREATE TABLE ${P}_$i (id BIGINT PRIMARY KEY, grp INT NOT NULL, payload VARCHAR(256) NOT NULL, sent_ms BIGINT NOT NULL) ENGINE=InnoDB"
  TGT "CREATE TABLE ${P}_${i}_mirror (id BIGINT PRIMARY KEY, grp INT NOT NULL, payload VARCHAR(256) NOT NULL, sent_ms BIGINT NOT NULL) ENGINE=InnoDB"
  SRC "INSERT INTO ${P}_$i (id,grp,payload,sent_ms) SELECT n, n%16, CONCAT('k-',n), UNIX_TIMESTAMP()*1000 FROM (SELECT a.N + b.N*10 + c.N*100 + d.N*1000 + e.N*10000 + 1 n FROM (SELECT 0 N UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5 UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) a, (SELECT 0 N UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5 UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) b, (SELECT 0 N UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5 UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) c, (SELECT 0 N UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5 UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) d, (SELECT 0 N UNION SELECT 1 UNION SELECT 2) e) x WHERE n <= $ROWS"
done
echo "seeded $(SRC "SELECT COUNT(*) FROM ${P}_1") rows/table"

count_done() {
  local q="" i
  for i in $(seq 1 "$N"); do
    [ -n "$q" ] && q="$q UNION ALL "
    q="$q SELECT (SELECT COUNT(*) FROM ${P}_${i}_mirror) >= $ROWS AS ok"
  done
  TGT "SELECT COALESCE(SUM(ok),0) FROM ($q) s" 2>/dev/null || echo 0
}

echo "=== register (pattern ^${P}_[0-9]+$) ==="
t0=$(now_ms)
curl -s -m 30 -X POST http://127.0.0.1:31380/api/v1/cdc-tasks/batch \
  -H 'Content-Type: application/json' \
  -d "{\"captureId\":\"primary\",\"generation\":\"${P}-gen\",\"tablePattern\":\"^${P}_[0-9]+$\",\"targetSuffix\":\"_mirror\"}" \
  | python3 -c "import sys,json;d=json.load(sys.stdin);print('submitted',d.get('submitted'),'created',d.get('created'))" 2>/dev/null

for s in $(seq 1 120); do
  sleep 2
  ok=$(count_done)
  if [ $((s % 5)) -eq 0 ]; then
    echo "  t=$(( ($(now_ms) - t0) / 1000 ))s mirrors=$ok/$N"
  fi
  [ "${ok:-0}" -eq "$N" ] && break
done
elapsed=$(( $(now_ms) - t0 ))
echo "PEKKO_MULTI prefix=$P n=$N rows_per_table=$ROWS complete=$ok/$N elapsed_ms=$elapsed"

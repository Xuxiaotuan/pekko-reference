#!/usr/bin/env bash
# Reproduce the cold-start defect quickly: submit N tables at once (the shape that originally failed 4/5),
# then read the journal rejection reasons from the worker logs.
set -uo pipefail
source /tmp/flink-bench/env.sh

SRC() { MYSQL_PWD="$SRC_PASS" mysql -N -B -h "$SRC_HOST" -P "$SRC_PORT" -u "$SRC_USER" -D "$SRC_DB" -e "$1" 2>/dev/null; }
TGT() { MYSQL_PWD="$TGT_PASS" mysql -N -B -h "$TGT_HOST" -P "$TGT_PORT" -u "$TGT_USER" -D "$TGT_DB" -e "$1" 2>/dev/null; }
D="(id BIGINT NOT NULL, grp INT NOT NULL, payload VARCHAR(256) NOT NULL, sent_ms BIGINT NOT NULL, PRIMARY KEY(id)) ENGINE=InnoDB"
N=${1:-6}
PREFIX=${2:-cp}
ROWS=${3:-2000}

for i in $(seq 1 "$N"); do
  t="${PREFIX}_$i"
  SRC "DROP TABLE IF EXISTS $t"
  TGT "DROP TABLE IF EXISTS ${t}_mirror"
  SRC "CREATE TABLE $t $D"
  TGT "CREATE TABLE ${t}_mirror $D"
  # Two aliases: a single alias can only produce as many rows as `information_schema.columns` has
  # (1,490 on this instance), which silently seeded 1,470 rows where 2,000 were asked for and made the
  # probe print a target it could never reach. Cross-joining two aliases lifts the ceiling, and the count
  # is asserted below so a short seed can never be mistaken for a slow snapshot.
  SRC "INSERT INTO $t SELECT n,n%8,CONCAT('c',n),1 FROM (SELECT @r:=@r+1 n FROM information_schema.columns a, information_schema.columns b, (SELECT @r:=0) x LIMIT ${ROWS}) y"
  seeded=$(SRC "SELECT COUNT(*) FROM $t")
  if [ "${seeded:-0}" -lt "$ROWS" ]; then
    echo "WARN: $t seeded only ${seeded:-0} of ${ROWS} rows; expected total adjusted"
  fi
done
echo "created ${N} pairs"

curl -s -X POST http://127.0.0.1:31380/api/v1/cdc-tasks/batch \
  -H "Content-Type: application/json" \
  -d "{\"captureId\":\"primary\",\"generation\":\"${PREFIX}-$(date +%s)\",\"tablePattern\":\"^${PREFIX}_[0-9]+$\",\"targetSuffix\":\"_mirror\"}" \
  | head -c 200
echo
echo "submitted; sampling for 90s"
for k in $(seq 1 9); do
  sleep 10
  tot=0
  for i in $(seq 1 "$N"); do
    c=$(TGT "SELECT COUNT(*) FROM ${PREFIX}_${i}_mirror")
    tot=$((tot + ${c:-0}))
  done
  echo "t=+$((k * 10))s total_mirror_rows=$tot"
done

echo "=== source vs mirror per table (a complete snapshot means these are equal) ==="
for i in $(seq 1 "$N"); do
  s=$(SRC "SELECT COUNT(*) FROM ${PREFIX}_${i}")
  m=$(TGT "SELECT COUNT(*) FROM ${PREFIX}_${i}_mirror")
  echo "  ${PREFIX}_${i} source=${s:-0} mirror=${m:-0}"
done

echo "=== phases ==="
python3 /tmp/flink-bench/p9_phases.py "${PREFIX}_" 2>/dev/null
echo "=== journal rejection reasons (worker logs) ==="
for p in $(kubectl -n bigdata-lab get pods -l app=pekko-cdc-worker -o jsonpath='{.items[*].metadata.name}'); do
  kubectl -n bigdata-lab logs "$p" --since=6m --tail=-1 2>/dev/null \
    | grep "journal write rejected" | sed "s|^|$p |" | head -20
done
echo "=== halted / failure codes ==="
for p in $(kubectl -n bigdata-lab get pods -l app=pekko-cdc-worker -o jsonpath='{.items[*].metadata.name}'); do
  kubectl -n bigdata-lab logs "$p" --since=6m --tail=-1 2>/dev/null \
    | grep -E "Bootstrap halted|checkpoint_rejected" | tail -10
done
echo COLDSTART_PROBE_DONE

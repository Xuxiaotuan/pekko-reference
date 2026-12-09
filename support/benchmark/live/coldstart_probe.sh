#!/usr/bin/env bash
# Reproduce the cold-start defect quickly: submit N tables at once (the shape that originally failed 4/5),
# then read the journal rejection reasons from the worker logs.
set -uo pipefail
source /tmp/flink-bench/env.sh

SRC() { mysql -N -B -h "$SRC_HOST" -P "$SRC_PORT" -u "$SRC_USER" -p"$SRC_PASS" -D "$SRC_DB" -e "$1" 2>/dev/null; }
TGT() { mysql -N -B -h "$TGT_HOST" -P "$TGT_PORT" -u "$TGT_USER" -p"$TGT_PASS" -D "$TGT_DB" -e "$1" 2>/dev/null; }
D="(id BIGINT NOT NULL, grp INT NOT NULL, payload VARCHAR(256) NOT NULL, sent_ms BIGINT NOT NULL, PRIMARY KEY(id)) ENGINE=InnoDB"
N=${1:-6}
PREFIX=${2:-cp}

for i in $(seq 1 "$N"); do
  t="${PREFIX}_$i"
  SRC "DROP TABLE IF EXISTS $t"
  TGT "DROP TABLE IF EXISTS ${t}_mirror"
  SRC "CREATE TABLE $t $D"
  TGT "CREATE TABLE ${t}_mirror $D"
  SRC "INSERT INTO $t SELECT n,n%8,CONCAT('c',n),1 FROM (SELECT @r:=@r+1 n FROM information_schema.columns a,(SELECT @r:=0) x LIMIT 2000) y"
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
  echo "t=+$((k * 10))s total_mirror_rows=$tot (target $((N * 2000)))"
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

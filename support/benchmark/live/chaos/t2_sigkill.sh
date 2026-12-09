#!/usr/bin/env bash
# Experiment 2: Capture single-point SIGKILL takeover.
#
# Kills the capture pod that currently owns the source lease (SIGKILL, no graceful shutdown) while a
# steady write stream is running, then measures how long the target takes to catch up again.
set -uo pipefail
source /tmp/flink-bench/bench_lib.sh

R=/tmp/flink-bench/results/chaos; mkdir -p "$R"
GEN="kill-$(date +%s)"
T=bench_kill_probe

echo "=== setup ==="
cancel_bench
sleep 3
SRC "DROP TABLE IF EXISTS $T"; TGT "DROP TABLE IF EXISTS ${T}_mirror"
make_table "$T"
register_pattern "^${T}$" "$GEN"
wait_phase "$T" STREAMING 300 || exit 1

echo "=== baseline write stream (5 rows) ==="
base=$((50000000 + RANDOM % 400000))
for i in 1 2 3 4 5; do
  SRC "INSERT INTO $T VALUES ($base+$i, $i, 'pre$i', UNIX_TIMESTAMP()*1000)" >/dev/null 2>&1
  sleep 0.2
done
sleep 3
echo "target rows before kill: $(TGT "SELECT COUNT(*) FROM ${T}_mirror")"

echo "=== identify lease owner ==="
OWNER=""
for p in $(kubectl -n bigdata-lab get pods -l app=pekko-cdc-capture -o name); do
  n=$(basename "$p")
  hit=$(kubectl -n bigdata-lab logs "$p" --tail=400 2>/dev/null | grep -c "BecomingOldest\|is now the leader\|Lease acquired\|owner=" || true)
  echo "  $n leadership-hints=$hit"
done
# The oldest pod owns the singleton lease in this cluster; pick by creation time as a deterministic tiebreak.
OWNER=$(kubectl -n bigdata-lab get pods -l app=pekko-cdc-capture -o json | python3 -c "
import json,sys
ps=sorted(json.load(sys.stdin)['items'], key=lambda p: p['metadata']['creationTimestamp'])
print(ps[0]['metadata']['name'])")
echo "killing (SIGKILL) capture pod: $OWNER"

BEFORE=$(TGT "SELECT COUNT(*) FROM ${T}_mirror")
echo "target rows just before kill: $BEFORE"

T0=$(date +%s%3N)
kubectl -n bigdata-lab delete pod "$OWNER" --grace-period=0 --force >/dev/null 2>&1
echo "pod deleted at t0"

echo "=== keep writing through the failover ==="
for i in $(seq 6 40); do
  SRC "INSERT INTO $T VALUES ($base+$i, $i, 'during$i', UNIX_TIMESTAMP()*1000)" >/dev/null 2>&1
  sleep 0.2
done

echo "=== wait for catch-up (target >= source count) ==="
SRC_N=$(SRC "SELECT COUNT(*) FROM $T")
for i in $(seq 1 120); do
  TGT_N=$(TGT "SELECT COUNT(*) FROM ${T}_mirror")
  if [ "${TGT_N:-0}" -ge "${SRC_N:-0}" ] && [ "${SRC_N:-0}" -gt 0 ]; then
    T1=$(date +%s%3N)
    echo "CAUGHT_UP source=$SRC_N target=$TGT_N takeover_ms=$((T1-T0))"
    break
  fi
  sleep 1
done
if [ -z "${T1:-}" ]; then
  T1=$(date +%s%3N)
  echo "NOT_CAUGHT_UP source=$SRC_N target=$(TGT "SELECT COUNT(*) FROM ${T}_mirror") elapsed_ms=$((T1-T0))"
fi

echo "=== pod state after kill ==="
kubectl -n bigdata-lab get pods -l app=pekko-cdc-capture
echo "=== task phase after failover: $(phase_of "$T") ==="
echo "=== final counts: source=$(SRC "SELECT COUNT(*) FROM $T") target=$(TGT "SELECT COUNT(*) FROM ${T}_mirror") ==="
echo SIGKILL_DONE

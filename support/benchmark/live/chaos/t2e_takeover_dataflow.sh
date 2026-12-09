#!/usr/bin/env bash
# The only takeover number a user cares about: kill the capture owner, then measure how long a row written
# AFTER the kill takes to appear in the target table.
#
# Two earlier attempts at this were wrong and are kept in the log for that reason:
#   - task phase ("is the table STREAMING again") is not a liveness signal: the worker keeps consuming the
#     durable shared log `L`, so a table can read STREAMING while no capture is writing anything new. That
#     produced bogus 382 ms and 501 ms "takeovers".
#   - choosing the victim as "the oldest pod" sometimes deleted a pod that did not hold the lease at all,
#     which measured nothing. The owner is now resolved from the lease table.
set -uo pipefail
source /tmp/flink-bench/bench_lib.sh

R=/tmp/flink-bench/results/chaos; mkdir -p "$R"
OUT="$R/takeover_dataflow.log"
[ -f "$OUT" ] || : > "$OUT"
log() { echo "$@" | tee -a "$OUT"; }
now_ms() { python3 -c 'import time;print(int(time.time()*1000))'; }

T=bench_kill_probe

ready_captures() {
  kubectl -n bigdata-lab get pods -l app=pekko-cdc-capture -o json 2>/dev/null | python3 -c "
import json, sys
try: ps = json.load(sys.stdin)['items']
except Exception: print('?'); raise SystemExit
print(sum(1 for p in ps if all(c.get('ready') for c in p.get('status', {}).get('containerStatuses', []) or [])))
"
}

# The capture that owns the binlog stream: the pod whose log has the newest activation/recovery line.
owner_pod() {
  kubectl -n bigdata-lab get pods -l app=pekko-cdc-capture -o name | sed 's|pod/||' | while read -r p; do
    ts=$(kubectl -n bigdata-lab logs "$p" --since=45m 2>/dev/null |
      grep -E "activated captureId=primary|owner recovered after source lock release" |
      tail -1 | awk '{print $1}')
    [ -n "$ts" ] && echo "$ts $p"
  done | sort | tail -1 | awk '{print $2}'
}

for _ in $(seq 1 40); do
  r=$(ready_captures)
  [ "$r" = "2" ] && break
  log "preflight waiting: ready=$r"
  sleep 3
done
[ "$r" = "2" ] || { log "preflight FAILED"; exit 2; }

# Make sure the table exists and is converging before we start.
SRC "DROP TABLE IF EXISTS $T" >/dev/null 2>&1
TGT "DROP TABLE IF EXISTS ${T}_mirror" >/dev/null 2>&1
make_table "$T"
cancel_bench >/dev/null 2>&1
sleep 2
register_pattern "^${T}$" "flow-$(date +%s)" >/dev/null 2>&1
wait_phase "$T" STREAMING 240 || { log "table never reached STREAMING"; exit 3; }
log "table $T streaming; owner=$(owner_pod)"

OWNER=$(owner_pod)
[ -n "$OWNER" ] || { log "no owner identified"; exit 4; }

# Warm up so the stream is definitely live.
base=$((60000000 + RANDOM % 400000))
for i in 1 2 3; do
  SRC "INSERT INTO $T VALUES ($base+$i, $i, 'warm$i', UNIX_TIMESTAMP()*1000)" >/dev/null 2>&1
done
for _ in $(seq 1 40); do
  [ "$(TGT "SELECT COUNT(*) FROM ${T}_mirror WHERE id > $base AND id <= $base+3" 2>/dev/null)" = "3" ] && break
  sleep 0.25
done
log "warm-up rows replicated"

T0=$(now_ms)
log "t0 delete owner $OWNER at $(date +%H:%M:%S.%3N)"
kubectl -n bigdata-lab delete pod "$OWNER" --wait=false >/dev/null 2>&1

# The marker row is written immediately after the kill: it cannot have been replicated by the dead capture.
marker=$((70000000 + RANDOM % 400000))
sleep 0.3
SRC "INSERT INTO $T VALUES ($marker, 1, 'after-kill', UNIX_TIMESTAMP()*1000)" >/dev/null 2>&1
WROTE=$(now_ms)
log "marker row $marker written at $(date +%H:%M:%S.%3N)"

DEADLINE=$((T0 + 180000))
while [ "$(now_ms)" -lt "$DEADLINE" ]; do
  if [ "$(TGT "SELECT COUNT(*) FROM ${T}_mirror WHERE id = $marker" 2>/dev/null)" = "1" ]; then
    DONE=$(now_ms)
    log "marker visible at $(date +%H:%M:%S.%3N)"
    log ""
    log "  delete -> marker visible : $((DONE - T0)) ms"
    log "  write  -> marker visible : $((DONE - WROTE)) ms"
    log "TAKEOVER_DATAFLOW_DONE"
    exit 0
  fi
  sleep 0.2
done
log "RESULT: marker never appeared within 180s"
exit 1

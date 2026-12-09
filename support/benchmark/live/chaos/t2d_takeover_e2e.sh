#!/usr/bin/env bash
# End-to-end takeover: delete the capture owner, then wait until a table is actually STREAMING again.
#
# Why this exists next to t2c: that script stops the clock when the *lease* is recovered, which is the
# moment the capture-side log says "owner recovered after source lock release". But the domain is not
# usable then - it still has to open the state store, run startup GC, and start the Debezium engine. On
# this footprint that is ~2.5 s, and it is what a user experiences. Measuring only the lease made the
# total look like 2 s when the table was actually down for ~4.5 s.
set -uo pipefail
source /tmp/flink-bench/bench_lib.sh

R=/tmp/flink-bench/results/chaos; mkdir -p "$R"
OUT="$R/takeover_e2e.log"
[ -f "$OUT" ] || : > "$OUT"
log() { echo "$@" | tee -a "$OUT"; }
now_ms() { python3 -c 'import time;print(int(time.time()*1000))'; }

ready_captures() {
  kubectl -n bigdata-lab get pods -l app=pekko-cdc-capture -o json 2>/dev/null | python3 -c "
import json, sys
try: ps = json.load(sys.stdin)['items']
except Exception: print('?'); raise SystemExit
print(sum(1 for p in ps if all(c.get('ready') for c in p.get('status', {}).get('containerStatuses', []) or [])))
"
}

unreachable_members() {
  local pod
  pod=$(kubectl -n bigdata-lab get pods -l app=pekko-cdc-capture -o name | sed 's|pod/||' | head -1)
  kubectl -n bigdata-lab exec "$pod" -- sh -c "curl -s localhost:8558/cluster/members" 2>/dev/null | python3 -c "
import json, sys
try: ms = json.load(sys.stdin)['members']
except Exception: print(99); raise SystemExit
print(sum(1 for m in ms if m.get('status') != 'Up'))
" 2>/dev/null || echo 99
}

# Same discipline as t2c: never measure a cluster that is still converging.
for _ in $(seq 1 60); do
  r=$(ready_captures); u=$(unreachable_members)
  if [ "$r" = "2" ] && [ "$u" = "0" ]; then break; fi
  log "preflight waiting: ready=$r unreachable=$u"
  sleep 3
done
[ "$r" = "2" ] && [ "$u" = "0" ] || { log "preflight FAILED"; exit 2; }
log "preflight ok: ready=2 unreachable=0"

# A table to watch. Prefer one that is already streaming so the clock starts from a healthy state.
TARGET_TABLE="bench_kill_probe"
if [ "$(phase_of "$TARGET_TABLE")" != "STREAMING" ]; then
  TARGET_TABLE=$(all_tasks | awk -F'\t' '$2=="STREAMING"{print $1; exit}')
fi
[ -n "$TARGET_TABLE" ] || { log "no STREAMING table to watch"; exit 3; }
log "watching table: $TARGET_TABLE (phase=$(phase_of "$TARGET_TABLE"))"

owner_pod() {
  # The owner is the pod whose log carries the most recent `activated captureId=` line. Matching on
  # source-MySQL sessions does not work: the capture's connections are SNATed to the node IP
  # (observed as `192.168.31.251:<port>`), so a pod cannot be identified by its own address. Choosing the
  # oldest pod also fails, because ownership drifts - one run "measured" 382 ms simply because the
  # deleted pod had never held the lease.
  kubectl -n bigdata-lab get pods -l app=pekko-cdc-capture -o name | sed 's|pod/||' | while read -r p; do
    ts=$(kubectl -n bigdata-lab logs "$p" --since=30m 2>/dev/null |
      grep -E "activated captureId=primary|owner recovered after source lock release" |
      tail -1 | awk '{print $1}')
    [ -n "$ts" ] && echo "$ts $p"
  done | sort | tail -1 | awk '{print $2}'
}

OWNER=$(owner_pod) || { log "could not identify the lease owner (no pod has a source session)"; exit 4; }
T0=$(now_ms)
log "t0 delete $OWNER at $(date +%H:%M:%S.%3N)"
kubectl -n bigdata-lab delete pod "$OWNER" --wait=false >/dev/null 2>&1

# t1: capture says it owns the source again.  t2: the table is streaming again.
T1=""
DEADLINE=$((T0 + 180000))
while [ "$(now_ms)" -lt "$DEADLINE" ]; do
  if [ -z "$T1" ]; then
    hit=$(kubectl -n bigdata-lab logs -l app=pekko-cdc-capture --since=6m 2>/dev/null |
      grep -c "owner recovered after source lock release" || true)
    if [ "${hit:-0}" -ge 1 ]; then T1=$(now_ms); fi
  fi
  if [ "$(phase_of "$TARGET_TABLE")" = "STREAMING" ]; then
    T2=$(now_ms)
    log "t2 table STREAMING again at $(date +%H:%M:%S.%3N)"
    log ""
    [ -n "$T1" ] && log "  lease recovered : $((T1 - T0)) ms"
    log "  end-to-end      : $((T2 - T0)) ms   (delete -> table streaming)"
    log "TAKEOVER_E2E_DONE"
    exit 0
  fi
  sleep 0.25
done
log "RESULT: table never returned to STREAMING within 180s"
exit 1

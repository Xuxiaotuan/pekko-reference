#!/usr/bin/env bash
# Where does a handoff actually spend its time?
#
# A takeover is three intervals, and only the last one is the lease retry:
#
#   t0  kubectl delete issued
#   t1  the outgoing pod's source session disappears  -> GET_LOCK is free from here
#   t2  the standby logs "owner recovered after source lock release"
#
# t1-t0 is the outgoing pod's own coordinated shutdown: in `CdcCaptureRuntimeMain` the task that calls
# `runtime.stop()` (and therefore closes the Debezium engine and the source connection) is registered on
# `PhaseBeforeActorSystemTerminate`, the last phase. Everything before it - http unbind, service requests,
# cluster leave - runs while the source lock is still held, so the standby cannot proceed no matter how
# fast it retries.
#
# t2-t1 is what the retry policy controls. This script separates the two so a regression can be blamed on
# the right one. It also follows the terminating pod's log, so the shutdown phases are visible directly.
set -uo pipefail
source /tmp/flink-bench/bench_lib.sh

R=/tmp/flink-bench/results/chaos; mkdir -p "$R"
OUT="$R/handoff_breakdown.log"
[ -f "$OUT" ] || : > "$OUT"
log() { echo "$@" | tee -a "$OUT"; }

now_ms() { python3 -c 'import time;print(int(time.time()*1000))'; }

to_epoch_ms() {
  python3 - "$1" <<'PY'
import datetime, sys
h, m, rest = sys.argv[1].split(":")
s, ms = rest.split(".")
now = datetime.datetime.now()
t = now.replace(hour=int(h), minute=int(m), second=int(s), microsecond=int(ms.ljust(3, "0")) * 1000)
if t > now + datetime.timedelta(minutes=5):
    t -= datetime.timedelta(days=1)
print(int(t.timestamp() * 1000))
PY
}

# Source sessions opened *by this pod*. Counting every session of the capture account is useless: the
# standby holds its own while it probes. Matching on the pod IP is what identifies the departing owner.
source_sessions_from() {
  local ip="$1"
  SRC "SELECT COUNT(*) FROM information_schema.processlist WHERE USER='$SRC_USER' AND HOST LIKE '${ip}:%'" 2>/dev/null | head -1
}

pod_age_s() {
  kubectl -n bigdata-lab get pod "$1" -o jsonpath='{.metadata.creationTimestamp}' 2>/dev/null |
    python3 -c "
import datetime, sys
ts = sys.stdin.read().strip()
if not ts:
    print(-1); raise SystemExit
t = datetime.datetime.fromisoformat(ts.replace('Z', '+00:00'))
print(int((datetime.datetime.now(datetime.timezone.utc) - t).total_seconds()))
"
}

ready_captures() {
  kubectl -n bigdata-lab get pods -l app=pekko-cdc-capture -o json 2>/dev/null | python3 -c "
import json, sys
try:
    ps = json.load(sys.stdin)['items']
except Exception:
    print('?'); raise SystemExit
print(sum(1 for p in ps if all(c.get('ready') for c in p.get('status', {}).get('containerStatuses', []) or [])))
"
}

takeover_line() {
  local pod
  for pod in $(kubectl -n bigdata-lab get pods -l app=pekko-cdc-capture -o name | sed 's|pod/||'); do
    kubectl -n bigdata-lab logs "$pod" --since=12m 2>/dev/null |
      grep "owner recovered after source lock release" | tail -1 | sed "s|^|$pod |"
  done | tail -1
}

owner_pod() {
  # Pick the pod that is actually consuming: the owner emits capture/reconciliation activity, the standby is
  # silent (it hosts no entity at all). `kubectl logs --tail` keeps this fast - reading `--since=45m` from a
  # pod that has replicated 128k rows takes minutes and appeared as a hang.
  #
  # Two other approaches were tried and dropped: matching source-MySQL sessions fails because capture
  # connections are SNATed to the node IP, and "oldest pod" is wrong because ownership drifts (one run
  # "measured" 382 ms by deleting a pod that held no lease).
  local best="" bestn=0 p n
  for p in $(kubectl -n bigdata-lab get pods -l app=pekko-cdc-capture -o name | sed 's|pod/||'); do
    n=$(kubectl -n bigdata-lab logs "$p" --tail=120 2>/dev/null |
      grep -cE "capture=primary|CDC tail batch applied|owner recovered after source lock release")
    if [ "${n:-0}" -gt "$bestn" ]; then bestn=$n; best=$p; fi
  done
  [ "$bestn" -gt 0 ] && echo "$best"
}
OWNER=$(owner_pod) || exit 4
# Pre-flight gate. Every contaminated sample in this campaign had one of these smells, and a slow reading
# is worthless if the cluster was still settling:
#   - fewer than two ready capture pods (a rollout is mid-flight, so the "standby" is not actually up);
#   - unreachable members (SBR has to down them, which costs stable-after = 20 s);
#   - a takeover in the last 20 s (the previous run's replacement is still converging).
# Refuse to measure rather than produce another unexplained number.
wait_for_settled_cluster() {
  local deadline=$(( $(now_ms) + 180000 ))
  while [ "$(now_ms)" -lt "$deadline" ]; do
    local ready members_unreachable gap
    ready=$(ready_captures)
    members_unreachable=$(kubectl -n bigdata-lab exec "$(kubectl -n bigdata-lab get pods -l app=pekko-cdc-capture -o name | sed 's|pod/||' | head -1)" \
      -- sh -c "curl -s localhost:8558/cluster/members" 2>/dev/null | python3 -c "
import json, sys
try:
    ms = json.load(sys.stdin)['members']
except Exception:
    print(99); raise SystemExit
print(sum(1 for m in ms if m.get('status') != 'Up'))
" 2>/dev/null || echo 99)
    gap=999
    local prev
    prev=$(takeover_line)
    if [ -n "$prev" ]; then
      gap=$(( ($(now_ms) - $(to_epoch_ms "$(echo "$prev" | awk '{print $2}')")) / 1000 ))
    fi
    if [ "$ready" = "2" ] && [ "$members_unreachable" = "0" ] && [ "$gap" -ge 25 ]; then
      log "preflight ok: ready=2 unreachable=0 last-takeover=${gap}s ago"
      return 0
    fi
    log "preflight waiting: ready=$ready unreachable=$members_unreachable last-takeover=${gap}s (need ready=2, 0, >=25s)"
    sleep 5
  done
  log "preflight FAILED: cluster did not settle in 180s; refusing to measure"
  return 1
}

OWNER_IP=$(kubectl -n bigdata-lab get pod "$OWNER" -o jsonpath='{.status.podIP}' 2>/dev/null)
log ""
log "=== handoff breakdown ==="
wait_for_settled_cluster || exit 2
log "lease owner: $OWNER (ip=$OWNER_IP age=$(pod_age_s "$OWNER")s) ready-captures=$(ready_captures)"
BEFORE=$(takeover_line)
PREV_MS=0
if [ -n "$BEFORE" ]; then
  PREV_STAMP=$(echo "$BEFORE" | awk '{print $2}')
  PREV_MS=$(to_epoch_ms "$PREV_STAMP")
  log "previous takeover at $PREV_STAMP"
fi
log "source sessions from owner: $(source_sessions_from "$OWNER_IP")"

# Follow the doomed pod's log so the shutdown phases land in our file before it is reaped.
PODLOG="$R/terminating_$OWNER.log"
kubectl -n bigdata-lab logs -f "$OWNER" >"$PODLOG" 2>&1 &
LOG_PID=$!

sleep 2
T0=$(now_ms); log "t0 delete at $(date +%H:%M:%S.%3N)"

T_SESSION=""
kubectl -n bigdata-lab delete pod "$OWNER" --wait=false >/dev/null 2>&1

DEADLINE=$((T0 + 180000))
SAMPLE_DEADLINE=$((T0 + 60000))
T1=""
while [ "$(now_ms)" -lt "$DEADLINE" ]; do
  # t1: first sample where the outgoing pod's source sessions are gone.
  if [ -z "$T1" ] && [ "$(now_ms)" -lt "$SAMPLE_DEADLINE" ]; then
    if [ "$(source_sessions_from "$OWNER_IP")" = "0" ]; then
      T1=$(now_ms); T_SESSION=$T1
      log "t1 source session gone at $(date +%H:%M:%S.%3N) (lock free)"
    fi
  fi
  LINE=$(takeover_line)
  if [ -n "$LINE" ] && [ "$LINE" != "$BEFORE" ]; then break; fi
  sleep 0.15
done

kill "$LOG_PID" 2>/dev/null; wait "$LOG_PID" 2>/dev/null

if [ -z "$LINE" ] || [ "$LINE" = "$BEFORE" ]; then
  log "RESULT: no takeover within 180s"
  exit 1
fi

STAMP=$(echo "$LINE" | awk '{print $2}')
POD=$(echo "$LINE" | awk '{print $1}')
T2=$(to_epoch_ms "$STAMP")

log "t2 takeover on $POD at $STAMP"
log ""
if [ -n "$T1" ]; then
  log "  t0 -> t1  outgoing pod still holding the lock : $((T1 - T0)) ms   (coordinated shutdown)"
  log "  t1 -> t2  lease handoff after the lock freed  : $((T2 - T1)) ms   (retry policy)"
else
  log "  t0 -> t1  not observed (sessions never reached 0 within 60s)"
fi
log "  t0 -> t2  total                              : $((T2 - T0)) ms"
if [ "$PREV_MS" -gt 0 ]; then
  log "  prev -> t2 gap before this handoff          : $((T2 - PREV_MS)) ms   (flip-flop detector)"
fi
log "  ready captures at delete time               : $(ready_captures)"
log ""
log "--- shutdown phases seen in the terminating pod ---"
grep -E "CoordinatedShutdown|Phase|Shutting down|Terminat|stopped|Leav" "$PODLOG" 2>/dev/null | tail -25 | tee -a "$OUT"
log "HANDOFF_BREAKDOWN_DONE"

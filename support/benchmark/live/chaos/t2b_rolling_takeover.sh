#!/usr/bin/env bash
# Experiment 2b: *graceful* rolling switchover, timed to binlog takeover.
#
# Deliberately different from t2_sigkill.sh, because the two measure different things and that
# difference is the whole point:
#
#   t2_sigkill.sh        SIGKILL (--grace-period=0 --force) -> end-to-end catch-up at the target
#   t2b_rolling_takeover SIGTERM (normal rollout)            -> the instant the standby owns the binlog
#
# The `542 ms` figure this repository used to quote was the second one. Re-measuring it with the first
# definition is what made it look like a 63x regression, so both are worth having numbers for.
#
# The takeover instant is the capture's own log line
#   `CDC capture owner recovered after source lock release capture=<id> oldAttempt=<uuid>`
# which is emitted by CdcCaptureRuntime when the new owner has acquired the source lock and can start
# consuming. Nothing after that is included: no consumer re-admission, no replay to the target.
set -uo pipefail
source /tmp/flink-bench/bench_lib.sh

R=/tmp/flink-bench/results/chaos; mkdir -p "$R"
OUT="$R/rolling_takeover.log"
: > "$OUT"
log() { echo "$@" | tee -a "$OUT"; }

# epoch millis for an `HH:mm:ss.SSS` timestamp on the local day.
to_epoch_ms() {
  python3 - "$1" <<'PY'
import datetime, sys
h, m, rest = sys.argv[1].split(":")
s, ms = rest.split(".")
now = datetime.datetime.now()
t = now.replace(hour=int(h), minute=int(m), second=int(s), microsecond=int(ms.ljust(3, "0")) * 1000)
# A takeover that crosses midnight would otherwise land a day in the past.
if t > now + datetime.timedelta(minutes=5):
    t -= datetime.timedelta(days=1)
print(int(t.timestamp() * 1000))
PY
}

# Cluster shape at the moment of the handoff. Needed because a takeover can wait on membership
# convergence rather than on the lease, and the two are indistinguishable from latency alone: a stale
# member left over from a concurrent rollout has to be downed by SBR, and that costs `stable-after`.
membership() {
  local pod="$1"
  kubectl -n bigdata-lab exec "$pod" -- sh -c "curl -s localhost:8558/cluster/members" 2>/dev/null |
    python3 -c "
import json, sys
try:
    d = json.load(sys.stdin)
except Exception:
    print('members=unknown unreachable=unknown')
    raise SystemExit
ms = d.get('members') or []
print('members=%d unreachable=%d roles=%s' % (
    len(ms),
    sum(1 for m in ms if m.get('status') != 'Up'),
    ','.join(sorted({r for m in ms for r in (m.get('roles') or []) if r != 'dc-default'}))))
"
}

takeover_line() {
  # Newest takeover line across the surviving capture pods.
  local pod
  for pod in $(kubectl -n bigdata-lab get pods -l app=pekko-cdc-capture -o name | sed 's|pod/||'); do
    kubectl -n bigdata-lab logs "$pod" --since=10m 2>/dev/null |
      grep "owner recovered after source lock release" | tail -1 | sed "s|^|$pod |"
  done | tail -1
}

log "=== rolling switchover: graceful delete of the lease owner ==="
log "capture pods before:"
kubectl -n bigdata-lab get pods -l app=pekko-cdc-capture -o name | sed 's|pod/||' | sed 's/^/  /' | tee -a "$OUT"

OWNER=$(kubectl -n bigdata-lab get pods -l app=pekko-cdc-capture -o json | python3 -c "
import json,sys
ps=sorted(json.load(sys.stdin)['items'], key=lambda p: p['metadata']['creationTimestamp'])
print(ps[0]['metadata']['name'])
")
log "lease owner (oldest capture pod): $OWNER"

BEFORE=$(takeover_line)
log "last takeover line before this run: ${BEFORE:-<none>}"

SURVIVOR=$(kubectl -n bigdata-lab get pods -l app=pekko-cdc-capture -o name | sed 's|pod/||' | grep -v "^$OWNER$" | head -1)
log "membership before delete ($SURVIVOR): $(membership "$SURVIVOR")"
SBR=$(kubectl -n bigdata-lab exec "$SURVIVOR" -- sh -c 'grep -h "active-strategy" /opt/docker/conf/application-cdc-runtime.conf 2>/dev/null | tail -1' 2>/dev/null)
log "effective config strategy line: ${SBR:-<inherited, not overridden>}"

T0=$(python3 -c 'import time;print(int(time.time()*1000))')
log "graceful delete at $(date +%H:%M:%S.%3N) (epoch_ms=$T0)"

# Default grace period: this is a rollout, not a crash.
kubectl -n bigdata-lab delete pod "$OWNER" --wait=false >/dev/null 2>&1

DEADLINE=$((T0 + 180000))
LINE=""
while [ "$(python3 -c 'import time;print(int(time.time()*1000))')" -lt "$DEADLINE" ]; do
  LINE=$(takeover_line)
  if [ -n "$LINE" ] && [ "$LINE" != "$BEFORE" ]; then break; fi
  sleep 0.2
done

if [ -z "$LINE" ] || [ "$LINE" = "$BEFORE" ]; then
  log "RESULT: no takeover line within 180s"
  exit 1
fi

STAMP=$(echo "$LINE" | awk '{print $2}')
POD=$(echo "$LINE" | awk '{print $1}')
T1=$(to_epoch_ms "$STAMP")
DELTA=$((T1 - T0))

log "takeover on pod $POD at $STAMP"
log "membership at takeover: $(membership "$POD")"
log "binlog_takeover_ms=$DELTA"
log "=== for contrast ==="
log "  graceful SIGTERM -> binlog takeover : ${DELTA} ms   (this script)"
log "  SIGKILL         -> target caught up : ~33000 ms      (t2_sigkill.sh)"
log "ROLLING_TAKEOVER_DONE"

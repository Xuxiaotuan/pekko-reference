#!/usr/bin/env bash
# Takeover, measured on the mechanism that actually decides it.
#
# Before local election a handoff was gated on cluster gossip: the idle pod hosted no entity, so the
# successor only started after the dead member was removed (~2.1 s, outside this codebase). Now every
# pod runs a local domain actor and polls the lease row plus the previous owner's `GET_LOCK`.
#
# Two numbers, both measured without scraping logs for the trigger:
#   delete_to_lease_ms  - poll `pekko_cdc_capture_owner_v1.owner_epoch` every 100 ms until it changes.
#                         This is the election: it is what the local probe owns.
#   domain_total_ms     - the successor's own `CDC capture domain started ... totalMs=N` line, read
#                         afterwards. It is the runtime's authoritative timing of `startDomain`
#                         (acquire + store init + startup GC + engine start), so delete -> usable is
#                         `delete_to_lease_ms + domain_total_ms`, with no polling guesswork.
#
# Usage: t2f_takeover_election.sh [graceful|force] [samples]
set -uo pipefail
source /tmp/flink-bench/bench_lib.sh

R=/tmp/flink-bench/results/chaos; mkdir -p "$R"
MODE="${1:-graceful}"
SAMPLES="${2:-3}"
OUT="$R/takeover_election_${MODE}.log"
[ -f "$OUT" ] || : > "$OUT"
log() { echo "$@" | tee -a "$OUT"; }
now_ms() { python3 -c 'import time;print(int(time.time()*1000))'; }

ready_captures() {
  kubectl -n bigdata-lab get pods -l app=pekko-cdc-capture -o json 2>/dev/null | python3 -c "
import json, sys
try: ps = json.load(sys.stdin)['items']
except Exception: print(-1); raise SystemExit
print(sum(1 for p in ps if all(c.get('ready') for c in p.get('status', {}).get('containerStatuses', []) or [])))
"
}

unreachable_members() {
  local pod
  pod=$(kubectl -n bigdata-lab get pods -l app=pekko-cdc-capture -o name | sed 's|pod/||' | head -1)
  kubectl -n bigdata-lab exec "$pod" -- sh -c "curl -s localhost:8558/cluster/members" 2>/dev/null | python3 -c "
import json, sys
try: ms = json.load(sys.stdin)['members']
except Exception: print(-1); raise SystemExit
print(sum(1 for m in ms if m.get('status') != 'Up'))
" 2>/dev/null || echo -1
}

owner_epoch() {
  TGT "SELECT owner_epoch FROM pekko_cdc_capture_owner_v1 WHERE capture_id='primary'" 2>/dev/null
}

# The pod whose log carries `CDC capture lease acquired ... epoch=<current>`.
owner_pod() {
  local epoch pod
  epoch=$(owner_epoch)
  [ -n "$epoch" ] || return 1
  for pod in $(kubectl -n bigdata-lab get pods -l app=pekko-cdc-capture -o name | sed 's|pod/||'); do
    # `grep -q` would exit early, SIGPIPE the log stream and - under `set -o pipefail` - make the whole
    # pipeline look like a failure. Count instead and read the stream to the end.
    hits=$(kubectl -n bigdata-lab logs "$pod" --tail=100000 2>/dev/null |
      grep -cE "CDC capture lease acquired capture=primary epoch=$epoch([^0-9]|$)" || true)
    if [ "${hits:-0}" -gt 0 ]; then echo "$pod"; return 0; fi
  done
  return 1
}

wait_settled() {
  local deadline=$(( $(now_ms) + 180000 )) r u
  while [ "$(now_ms)" -lt "$deadline" ]; do
    r=$(ready_captures); u=$(unreachable_members)
    if [ "$r" = "2" ] && [ "$u" = "0" ]; then return 0; fi
    log "preflight waiting: ready=$r unreachable=$u (need 2/0)"
    sleep 4
  done
  return 1
}

# Newest `capture domain started` line in the cluster, as "<pod>\t<log line>".
latest_domain_start() {
  local pod line best=""
  for pod in $(kubectl -n bigdata-lab get pods -l app=pekko-cdc-capture -o name | sed 's|pod/||'); do
    line=$(kubectl -n bigdata-lab logs "$pod" --tail=600 2>/dev/null | grep "CDC capture domain started" | tail -1)
    [ -n "$line" ] || continue
    best="$pod"$'\t'"$line"
  done
  echo "$best"
}

if ! wait_settled; then log "preflight FAILED (cluster not settled)"; exit 2; fi

for sample in $(seq 1 "$SAMPLES"); do
  log ""
  log "=== sample $sample/$SAMPLES mode=$MODE ==="

  OWNER=$(owner_pod) || { log "no owner identified"; exit 4; }
  EPOCH_BEFORE=$(owner_epoch)
  log "owner=$OWNER epoch_before=$EPOCH_BEFORE"

  T0=$(now_ms)
  log "t0 delete $OWNER at $(date +%H:%M:%S.%3N)"
  if [ "$MODE" = "force" ]; then
    kubectl -n bigdata-lab delete pod "$OWNER" --grace-period=0 --force --wait=false >/dev/null 2>&1
  else
    kubectl -n bigdata-lab delete pod "$OWNER" --wait=false >/dev/null 2>&1
  fi

  DEADLINE=$((T0 + 120000))
  EPOCH_AFTER=""
  T_LEASE=""
  while [ "$(now_ms)" -lt "$DEADLINE" ]; do
    E=$(owner_epoch)
    if [ -n "$E" ] && [ -n "$EPOCH_BEFORE" ] && [ "$E" != "$EPOCH_BEFORE" ]; then
      EPOCH_AFTER="$E"; T_LEASE=$(now_ms); break
    fi
    sleep 0.1
  done

  if [ -z "$T_LEASE" ]; then
    log "RESULT_LEASE TIMEOUT mode=$MODE"
  else
    log "lease: epoch $EPOCH_BEFORE -> $EPOCH_AFTER"
    log "RESULT_LEASE delete_to_lease_ms=$((T_LEASE - T0)) mode=$MODE"
  fi

  # The successor's own timing line appears a couple of seconds later; read it once it has.
  sleep 4
  LINE=$(latest_domain_start)
  if [ -n "$LINE" ]; then
    log "domain: $LINE"
    TOTAL=$(echo "$LINE" | grep -oE "totalMs=[0-9]+" | cut -d= -f2)
    if [ -n "$T_LEASE" ] && [ -n "$TOTAL" ]; then
      log "RESULT_SAMPLE delete_to_domain_ms=$(( (T_LEASE - T0) + TOTAL )) mode=$MODE domain_total_ms=$TOTAL"
    fi
  else
    log "RESULT_SAMPLE TIMEOUT (no domain start line) mode=$MODE"
  fi

  wait_settled || true
  sleep 10
done

log ""
log "TAKEOVER_ELECTION_DONE mode=$MODE samples=$SAMPLES"

#!/usr/bin/env bash
# The only takeover number a user cares about: kill the capture owner, then measure how long a row written
# AFTER the kill takes to appear in the target table.
#
# Three earlier attempts at this were wrong, and each taught the next version something:
#   - task phase ("is the table STREAMING again") is not a liveness signal: the worker keeps consuming the
#     durable shared log `L`, so a table can read STREAMING while no capture is writing anything new. That
#     produced bogus 382 ms and 501 ms "takeovers".
#   - choosing the victim as "the oldest pod" sometimes deleted a pod that did not hold the lease at all,
#     which measured nothing. The owner is now resolved from the pods' own activation logs.
#   - destroying and re-creating a table before measuring hit `target_owner_conflict` (a residual
#     `pekko_bootstrap_targets` row) and burned the whole budget in `wait_phase`. This version never touches
#     table lifecycle: it reuses a table that is already `STREAMING`.
#
# Usage: t2e_takeover_dataflow.sh [table] [samples]
set -uo pipefail
source /tmp/flink-bench/bench_lib.sh

R=/tmp/flink-bench/results/chaos; mkdir -p "$R"
OUT="$R/takeover_dataflow.log"
[ -f "$OUT" ] || : > "$OUT"
log() { echo "$@" | tee -a "$OUT"; }
now_ms() { python3 -c 'import time;print(int(time.time()*1000))'; }

TABLE_ARG="${1:-}"
SAMPLES="${2:-3}"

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

# Same discipline as t2c: never measure a cluster that is still converging. A rollout or an unreachable
# member makes the reading meaningless, and that defect already produced two bogus outliers.
wait_settled() {
  local deadline=$(( $(now_ms) + 180000 )) r u
  while [ "$(now_ms)" -lt "$deadline" ]; do
    r=$(ready_captures); u=$(unreachable_members)
    if [ "$r" = "2" ] && [ "$u" = "0" ]; then
      return 0
    fi
    log "preflight waiting: ready=$r unreachable=$u (need 2/0)"
    sleep 4
  done
  return 1
}

# Reuse an already-streaming table: no DROP, no re-register, no ownership conflict.
#
# It must also be IN SYNC (source and target row counts equal). A streaming table can be behind after a
# rough experiment, and a lagging stream would make every marker look slow for the wrong reason.
pick_table() {
  if [ -n "$TABLE_ARG" ]; then echo "$TABLE_ARG"; return; fi
  local cand tt sc tc cols
  for cand in $(all_tasks | awk -F'\t' '$2=="STREAMING"{print $1}'); do
    # The marker row is inserted with this exact column list, so a table with another shape cannot be
    # used - `source_v4_ddl` carries (id, seq_no, biz_date, title, remark) and silently rejected every
    # insert, which looked like "replication is broken" rather than "wrong table".
    cols=$(SRC "SELECT GROUP_CONCAT(COLUMN_NAME ORDER BY ORDINAL_POSITION) FROM information_schema.columns WHERE table_schema='$SRC_DB' AND table_name='$cand'" 2>/dev/null)
    [ "$cols" = "id,label,amount,note,updated_at,revision" ] || continue
    tt=$(TGT "SELECT target_table FROM pekko_cdc_tasks_v1 WHERE table_name='$cand' AND desired_state='RUNNING' AND phase='STREAMING' LIMIT 1" 2>/dev/null)
    [ -n "$tt" ] || continue
    sc=$(SRC "SELECT COUNT(*) FROM ${SRC_DB}.$cand" 2>/dev/null)
    tc=$(TGT "SELECT COUNT(*) FROM $tt" 2>/dev/null)
    if [ -n "$sc" ] && [ "$sc" = "$tc" ]; then echo "$cand"; return; fi
  done
}

misses=0

if ! wait_settled; then log "preflight FAILED (cluster not settled)"; exit 2; fi

for sample in $(seq 1 "$SAMPLES"); do
  log ""
  log "=== sample $sample/$SAMPLES ==="

  T=$(pick_table)
  [ -n "$T" ] || { log "no STREAMING table available"; exit 3; }

  # Target table name comes from the task record, not a guessed suffix.
  TT=$(TGT "SELECT target_table FROM pekko_cdc_tasks_v1 WHERE table_name='$T' AND desired_state='RUNNING' AND phase='STREAMING' LIMIT 1" 2>/dev/null)
  [ -n "$TT" ] || { log "no target table recorded for $T"; exit 3; }
  log "table=$T target=$TT"

  OWNER=$(owner_pod)
  [ -n "$OWNER" ] || { log "no owner identified"; exit 4; }

  # Warm-up: prove replication is live BEFORE the kill, otherwise a "slow" marker could be measuring a
  # stream that was already broken.
  warm=$((80000000 + RANDOM * 3 % 9000000))
  SRC "INSERT INTO $T (id,label,amount,note,updated_at,revision) VALUES ($warm,'warm',1.0,'w$sample',NOW(6),1)" >/dev/null 2>&1
  ok=0
  for _ in $(seq 1 120); do
    if [ "$(TGT "SELECT COUNT(*) FROM $TT WHERE id = $warm" 2>/dev/null)" = "1" ]; then ok=1; break; fi
    sleep 0.25
  done
  if [ "$ok" != "1" ]; then log "warm-up row never replicated - skipping sample"; misses=$((misses+1)); continue; fi
  log "warm-up replicated; owner=$OWNER"

  # t0: kill. The marker is written just after, so only the NEW capture can pick it up.
  T0=$(now_ms)
  log "t0 delete $OWNER at $(date +%H:%M:%S.%3N)"
  kubectl -n bigdata-lab delete pod "$OWNER" --wait=false >/dev/null 2>&1

  sleep 0.4
  marker=$((90000000 + RANDOM * 3 % 9000000))
  SRC "INSERT INTO $T (id,label,amount,note,updated_at,revision) VALUES ($marker,'after-kill',2.0,'m$sample',NOW(6),1)" >/dev/null 2>&1
  WROTE=$(now_ms)
  log "marker $marker written at $(date +%H:%M:%S.%3N)"

  DEADLINE=$((T0 + 180000))
  seen=""
  while [ "$(now_ms)" -lt "$DEADLINE" ]; do
    if [ "$(TGT "SELECT COUNT(*) FROM $TT WHERE id = $marker" 2>/dev/null)" = "1" ]; then
      DONE=$(now_ms); seen=1; break
    fi
    sleep 0.2
  done

  if [ -n "$seen" ]; then
    log "marker visible at $(date +%H:%M:%S.%3N)"
    log "RESULT_SAMPLE delete_to_row_ms=$((DONE - T0)) write_to_row_ms=$((DONE - WROTE)) table=$T"
  else
    log "RESULT_SAMPLE TIMEOUT table=$T"
    misses=$((misses+1))
  fi
  # Let the cluster settle again before the next sample deletes another owner.
  wait_settled || true
  sleep 15
done

log ""
log "SAMPLES_REQUESTED=$SAMPLES MISSES=$misses"
log "TAKEOVER_DATAFLOW_DONE"

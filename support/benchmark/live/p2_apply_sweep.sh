#!/bin/bash
# Single-table throughput: which mechanism actually beats the per-transaction RTT?
#
# Why this sweep exists
# --------------------
# Measuring `sub-span-parallelism` (K) alone produced no demonstrable gain: K=1 gave 1,264 rows/s median,
# K=4 gave 1,423, with overlapping ranges. The stated reason is Little's Law - `Lambda ~ B / RTT_commit` -
# and K only raises `W_inflight`, the number of *batches* in flight inside one table actor. At
# `RTT_commit ~ 52 ms` the round trip is the ceiling, so raising batch concurrency cannot help.
#
# `CdcTableSessionFactory` makes the two mechanisms **mutually exclusive**
# (`if (subSpanK > 1 || hasSecUk) baseCfg.copy(applyParallelism = 1)`), so with the shipped `K = 4` the
# target-side mechanism has never been exercised at all. `applyParallelism > 1` splits a batch by PK hash into
# up to 16 buckets, gives each its own connection and its own COMMIT, and runs them concurrently: it raises the
# number of *commits* in flight, which is the term Little's Law says is limiting.
#
# Three arms, same table shape, same burst, only the mechanism varies:
#   k1a1  one lane, one commit at a time            (baseline)
#   k4a1  four PK lanes inside one actor            (already measured, kept for contrast)
#   k1a4  four commits in flight on the target      (this script's point)
#
# Usage: ./p2_apply_sweep.sh k1a1 k4a1 k1a4      (arm names, in the order you want them)
set -u
cd /tmp/flink-bench
source ./env.sh >/dev/null 2>&1
OUT=results/p2apply
mkdir -p "$OUT"
chmod +x p2_ktput.py 2>/dev/null || true

# Snapshot the pristine ConfigMap once. Restoring from a saved copy is the only way to be sure the next arm
# starts from the deployment's real configuration; string editing to "remove what I added" is how a knob
# survives into the wrong arm.
kubectl -n bigdata-lab get cm pekko-cdc-worker-config -o json > "$OUT/cm-original.json"

apply_arm() {
  local K=$1 APPLY=$2
  python3 - "$K" "$APPLY" "$OUT/cm-original.json" <<'PY'
import json, sys
K, APPLY, src = sys.argv[1], sys.argv[2], sys.argv[3]
d = json.load(open(src))
s = d['data']['application-cdc-worker.conf']
lines = [l for l in s.split('\n') if 'sub-span-parallelism' not in l]

anchor_span = '      coalesce-ack-batches ='
if anchor_span not in s:
    raise SystemExit('ConfigMap layout changed: %r not found' % anchor_span)

out, did_span, did_apply = [], False, False
for l in lines:
    if 'apply-parallelism' in l:
        out.append('      apply-parallelism = %s' % APPLY)
        did_apply = True
        continue
    out.append(l)
    if l.startswith(anchor_span):
        out.append('      sub-span-parallelism = %s' % K)
        did_span = True
if not (did_span and did_apply):
    raise SystemExit('injection failed: span=%s apply=%s' % (did_span, did_apply))
d['data']['application-cdc-worker.conf'] = '\n'.join(out)
json.dump(d, open('/tmp/cm-arm.json', 'w'))
print('  injected sub-span-parallelism=%s apply-parallelism=%s' % (K, APPLY))
PY
}

roll() {
  kubectl apply -f /tmp/cm-arm.json >/dev/null
  kubectl -n bigdata-lab patch deploy/pekko-cdc-worker --type=merge \
    -p '{"spec":{"strategy":{"type":"RollingUpdate","rollingUpdate":{"maxSurge":0,"maxUnavailable":2}}}}' >/dev/null
  kubectl -n bigdata-lab rollout restart deploy/pekko-cdc-worker >/dev/null
  kubectl -n bigdata-lab rollout status deploy/pekko-cdc-worker --timeout=420s
}

# Archive worker logs BEFORE anything rolls the pods. The previous sweep restored the ConfigMap at the end,
# which rolled the pods and destroyed the logs of the runs that had just failed - that is why one arm's cause
# is still unknown. Evidence first, cleanup second.
#
# The 08:44 run also showed a subtler version of the same mistake: this was called right after `roll`, i.e. as
# soon as the new pods became ready, so the archive only contained the five seconds of start-up output and none
# of the arm's actual work. It is therefore called twice - once before the arm's rollout (to capture whatever the
# previous pods had) and once after the arm's measurements (to capture the arm itself).
archive_logs() {
  local tag=$1
  local suffix=${2:-}
  : > "$OUT/$tag$suffix.worker.log"
  for p in $(kubectl -n bigdata-lab get pods -l app=pekko-cdc-worker \
      -o jsonpath='{range .items[*]}{.metadata.name}{"\n"}{end}'); do
    kubectl -n bigdata-lab logs "$p" --tail=20000 2>/dev/null >> "$OUT/$tag$suffix.worker.log"
  done
  echo "  archived $(wc -l < "$OUT/$tag$suffix.worker.log") worker log lines -> $tag$suffix"
}

for arm in "$@"; do
  K=${arm#k}; K=${K%%a*}
  APPLY=${arm##*a}
  echo "=== $arm (K=$K apply=$APPLY) $(date +%H:%M:%S) ==="
  archive_logs "$arm" "-pre"
  apply_arm "$K" "$APPLY" || exit 1
  roll
  sleep 20
  ./p2_ktput.py --lane "$K" --reps 3 --txns 60 --rows-per-tx 100 \
    --out "$OUT/$arm.json" > "$OUT/$arm.log" 2>&1
  echo "  exit=$?"
  grep -E "^  (e2e|=== |WARN)" "$OUT/$arm.log" | tail -8
  archive_logs "$arm"
done

echo "=== restoring the pristine ConfigMap ==="
kubectl apply -f "$OUT/cm-original.json" >/dev/null
kubectl -n bigdata-lab rollout restart deploy/pekko-cdc-worker >/dev/null
kubectl -n bigdata-lab rollout status deploy/pekko-cdc-worker --timeout=420s
echo "APPLYSWEEP_DONE"

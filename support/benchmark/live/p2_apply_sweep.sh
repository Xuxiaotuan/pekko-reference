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

# Snapshot the pristine ConfigMap once, **without Kubernetes metadata**.
#
# `kubectl get -o json` includes `metadata.resourceVersion`, and feeding that back to `kubectl apply` is a
# guaranteed conflict on the second write: `the object has been modified; please apply your changes to the latest
# version and try again`. That is exactly what happened on 2026-12-10 - the snapshot carried one stale
# resourceVersion, so all three arm injections AND the final restore failed, every arm ran the original
# configuration, and the script printed APPLYSWEEP_DONE anyway. The three-arm comparison was therefore three
# repetitions of one configuration, not three arms.
#
# Three rules follow from that, and all three are enforced below:
#   1. Persist only `data`, never metadata; restore by GET-modify-PUT through a fresh read.
#   2. Fail loudly on every apply. A pipeline that keeps going after a failed config write measures the wrong thing.
#   3. Prove the arm took effect by reading the value back before measuring, not by trusting the apply's silence.
kubectl -n bigdata-lab get cm pekko-cdc-worker-config \
  -o jsonpath='{.data.application-cdc-worker\.conf}' > "$OUT/cm-original.conf"
if [ ! -s "$OUT/cm-original.conf" ]; then
  echo "ABORT: could not snapshot the worker ConfigMap data" >&2
  exit 2
fi

apply_arm() {
  local K=$1 APPLY=$2
  python3 - "$K" "$APPLY" "$OUT/cm-original.conf" <<'PY'
import sys
K, APPLY, src = sys.argv[1], sys.argv[2], sys.argv[3]
s = open(src, encoding='utf-8').read()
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
open('/tmp/cm-arm.conf', 'w', encoding='utf-8').write('\n'.join(out))
print('  injected sub-span-parallelism=%s apply-parallelism=%s' % (K, APPLY))
PY
  if [ ! -s /tmp/cm-arm.conf ]; then
    echo "ABORT: arm config was not produced" >&2
    exit 2
  fi
}

# Apply a conf file as the ConfigMap data, doing a fresh GET so the write always carries the current
# resourceVersion. `kubectl apply -f <saved json>` cannot be used here: the saved object carries a stale
# resourceVersion and is rejected with a Conflict, which is precisely how all three arms silently measured the
# original configuration on 2026-12-10.
put_conf() {
  local conf=$1
  python3 - "$conf" <<'PY'
import json, subprocess, sys
conf = open(sys.argv[1], encoding='utf-8').read()
get = subprocess.run(['kubectl', '-n', 'bigdata-lab', 'get', 'cm', 'pekko-cdc-worker-config', '-o', 'json'],
                     capture_output=True, text=True)
if get.returncode != 0:
    raise SystemExit('cannot read the worker ConfigMap: ' + get.stderr.strip())
doc = json.loads(get.stdout)
doc['data']['application-cdc-worker.conf'] = conf
put = subprocess.run(['kubectl', 'apply', '-f', '-'], input=json.dumps(doc), capture_output=True, text=True)
if put.returncode != 0:
    raise SystemExit('ConfigMap write failed: ' + (put.stderr.strip() or put.stdout.strip()))
print('  ' + put.stdout.strip().splitlines()[-1])
PY
}

# Read the live values back. An arm that did not take effect must never be measured: on 2026-12-10 all three
# arm writes failed and the script still ran three identical measurements and reported them as three arms.
assert_arm() {
  local K=$1 APPLY=$2
  local live
  live=$(kubectl -n bigdata-lab get cm pekko-cdc-worker-config \
    -o jsonpath='{.data.application-cdc-worker\.conf}' | grep -E 'apply-parallelism|sub-span-parallelism' | tr -d ' ' | tr '\n' ' ')
  echo "  live: $live"
  case "$live" in
    *"apply-parallelism=$APPLY"*) ;;
    *) echo "ABORT: apply-parallelism is not $APPLY after the write (live: $live)" >&2; exit 2 ;;
  esac
  case "$live" in
    *"sub-span-parallelism=$K"*) ;;
    *) echo "ABORT: sub-span-parallelism is not $K after the write (live: $live)" >&2; exit 2 ;;
  esac
}

roll() {
  local K=$1 APPLY=$2
  put_conf /tmp/cm-arm.conf || exit 2
  assert_arm "$K" "$APPLY"
  kubectl -n bigdata-lab patch deploy/pekko-cdc-worker --type=merge \
    -p '{"spec":{"strategy":{"type":"RollingUpdate","rollingUpdate":{"maxSurge":0,"maxUnavailable":2}}}}' >/dev/null
  kubectl -n bigdata-lab rollout restart deploy/pekko-cdc-worker >/dev/null
  kubectl -n bigdata-lab rollout status deploy/pekko-cdc-worker --timeout=420s || exit 2
}

# Archive worker logs BEFORE anything rolls the pods. The previous sweep restored the ConfigMap at the end,
# which rolled the pods and destroyed the logs of the runs that had just failed - that is why one arm's cause
# is still unknown. Evidence first, cleanup second.
#
# The 08:44 run also showed a subtler version of the same mistake: this was called right after `roll`, i.e. as
# soon as the new pods became ready, so the archive only contained the five seconds of start-up output and none
# of the arm's actual work. It is therefore called twice - once before the arm's rollout (to capture whatever the
# previous pods had) and once after the arm's measurements (to capture the arm itself).
# The sweep patches the worker's rolling strategy so a 2-replica rollout fits the 2-node footprint. That patch
# must be undone: on 2026-12-10 the cluster was left on `maxSurge=0 / maxUnavailable=2` (the manifest says `1/0`)
# while the script reported success. Snapshot before the first patch, restore at the end, then verify.
SURGE_BEFORE=$(kubectl -n bigdata-lab get deploy pekko-cdc-worker \
  -o jsonpath='{.spec.strategy.rollingUpdate.maxSurge}' 2>/dev/null)
UNAVAIL_BEFORE=$(kubectl -n bigdata-lab get deploy pekko-cdc-worker \
  -o jsonpath='{.spec.strategy.rollingUpdate.maxUnavailable}' 2>/dev/null)
SURGE_BEFORE=${SURGE_BEFORE:-1}
UNAVAIL_BEFORE=${UNAVAIL_BEFORE:-0}
echo "  rolling strategy before: maxSurge=$SURGE_BEFORE maxUnavailable=$UNAVAIL_BEFORE"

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
  roll "$K" "$APPLY"
  sleep 20
  ./p2_ktput.py --lane "$K" --reps 3 --txns 60 --rows-per-tx 100 \
    --out "$OUT/$arm.json" > "$OUT/$arm.log" 2>&1
  echo "  exit=$?"
  grep -E "^  (e2e|=== |WARN)" "$OUT/$arm.log" | tail -8
  archive_logs "$arm"
done

echo "=== restoring the pristine ConfigMap ==="
# Restore through the same fresh-GET path as the arms, and verify the values actually came back before declaring
# the sweep done. The previous version applied a saved JSON whose stale resourceVersion made every restore fail,
# then printed APPLYSWEEP_DONE while the deployment kept the last arm's settings.
put_conf "$OUT/cm-original.conf" || { echo "ABORT: restore failed" >&2; exit 2; }
kubectl -n bigdata-lab rollout restart deploy/pekko-cdc-worker >/dev/null
kubectl -n bigdata-lab rollout status deploy/pekko-cdc-worker --timeout=420s || exit 2
echo "  restored live values:"
kubectl -n bigdata-lab get cm pekko-cdc-worker-config \
  -o jsonpath='{.data.application-cdc-worker\.conf}' | grep -E 'apply-parallelism|sub-span-parallelism' | sed 's/^/    /'
# A `sub-span-parallelism` line that survives the restore means the restore did not take effect.
if kubectl -n bigdata-lab get cm pekko-cdc-worker-config \
    -o jsonpath='{.data.application-cdc-worker\.conf}' | grep -q 'sub-span-parallelism'; then
  echo "ABORT: restore left a sub-span-parallelism line behind" >&2
  exit 2
fi

echo "=== restoring the rolling strategy ==="
kubectl -n bigdata-lab patch deploy/pekko-cdc-worker --type=merge \
  -p "{\"spec\":{\"strategy\":{\"type\":\"RollingUpdate\",\"rollingUpdate\":{\"maxSurge\":$SURGE_BEFORE,\"maxUnavailable\":$UNAVAIL_BEFORE}}}}" \
  >/dev/null || { echo "ABORT: rolling strategy restore failed" >&2; exit 2; }
SURGE_NOW=$(kubectl -n bigdata-lab get deploy pekko-cdc-worker \
  -o jsonpath='{.spec.strategy.rollingUpdate.maxSurge}' 2>/dev/null)
UNAVAIL_NOW=$(kubectl -n bigdata-lab get deploy pekko-cdc-worker \
  -o jsonpath='{.spec.strategy.rollingUpdate.maxUnavailable}' 2>/dev/null)
echo "  rolling strategy now: maxSurge=$SURGE_NOW maxUnavailable=$UNAVAIL_NOW"
if [ "$SURGE_NOW" != "$SURGE_BEFORE" ] || [ "$UNAVAIL_NOW" != "$UNAVAIL_BEFORE" ]; then
  echo "ABORT: rolling strategy was not restored (expected $SURGE_BEFORE/$UNAVAIL_BEFORE)" >&2
  exit 2
fi

echo "APPLYSWEEP_DONE"

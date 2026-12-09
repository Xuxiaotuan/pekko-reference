#!/bin/bash
# Lane-scaling sweep: how much does `sub-span-parallelism = K` actually buy on one table?
#
# Both P2 claims in the paper ("single-table multi-pipeline concurrency" and "shrink the state-store
# write") were implemented earlier (K-lane pipeline with dual-lane barriers; ledger evidence reduced to a
# fixed-length SHA-256 digest; claim-first idempotency). What was never measured is the *speedup curve*
# after those changes, and where it saturates. This sweep produces it: same table shape, same 128,000
# rows, same target, only K varies, with `cdc.diagnostics.batch-shape` on so the per-segment breakdown
# comes from the same runs.
#
# The config lives in a ConfigMap mounted as a single file, so K is injected as one extra line inside the
# capture block and the deployment is rolled; the original ConfigMap is restored at the end.
#
# Usage: ./p2_lanes.sh 4 1 8      (K values, in the order you want them run)
set -u
cd /tmp/flink-bench
source ./env.sh >/dev/null 2>&1
OUT=results/p2lanes
mkdir -p "$OUT"

# rsync preserves the mode it was given, and a script that arrives without +x fails as "permission denied" -
# which reads like a missing file in a driver log and cost a restart here. Assert instead of hoping.
chmod +x p10b_measure.py p2_ktput.py p2_lanes.sh 2>/dev/null || true

patch_cm() {
  local K=$1
  kubectl -n bigdata-lab get cm pekko-cdc-worker-config -o json > /tmp/cm.json
  python3 - "$K" <<'PY'
import json, sys
K = sys.argv[1]
p = '/tmp/cm.json'
d = json.load(open(p))
s = d['data']['application-cdc-worker.conf']
s = '\n'.join(l for l in s.split('\n')
              if 'sub-span-parallelism' not in l and 'cdc.diagnostics.batch-shape' not in l)
if K != 'off':
    # Anchor on the line that actually exists in the ConfigMap. The first version of this script looked for
    # `coalesce-ack-batches = 8` and the real file has a different value, so the injection silently did nothing
    # and every "K" measured the same configuration. `str.replace` returns the string unchanged when the needle
    # is absent, which is exactly the kind of no-op that produces six identical numbers and looks like a result.
    anchor = '      coalesce-ack-batches ='
    if anchor not in s:
        raise SystemExit('ConfigMap layout changed: %r not found' % anchor)
    lines = s.split('\n')
    injected = False
    out = []
    for line in lines:
        out.append(line)
        if line.startswith(anchor):
            out.append('      sub-span-parallelism = %s' % K)
            injected = True
    if not injected:
        raise SystemExit('failed to inject sub-span-parallelism')
    s = '\n'.join(out)
    s = s.rstrip('\n') + '\ncdc.diagnostics.batch-shape = true\n'
d['data']['application-cdc-worker.conf'] = s
json.dump(d, open(p, 'w'))
print(f"  injected sub-span-parallelism={K}")
PY
  kubectl apply -f /tmp/cm.json >/dev/null
  # No surge. With the default strategy a third pod joins while the two old ones are still streaming, and on
  # this two-node footprint the new pod then misses its liveness window and gets killed mid-rollout (observed:
  # `0/1 Running`, `Liveness probe failed ... 8558: connect: connection refused`, restart loop). Taking both
  # replicas down first is slower to become ready but always converges.
  kubectl -n bigdata-lab patch deploy/pekko-cdc-worker --type=merge \
    -p '{"spec":{"strategy":{"type":"RollingUpdate","rollingUpdate":{"maxSurge":0,"maxUnavailable":2}}}}' >/dev/null
  kubectl -n bigdata-lab rollout restart deploy/pekko-cdc-worker >/dev/null
  kubectl -n bigdata-lab rollout status deploy/pekko-cdc-worker --timeout=420s
}

for K in "$@"; do
  echo "=== K=$K $(date +%H:%M:%S) ==="
  patch_cm "$K"
  sleep 20
  ./p10b_measure.py --reps 5 --rows 128000 --table "bench_p2k${K}" --out "results/p2lanes/k${K}" \
    > "results/p2lanes/k${K}.log" 2>&1
  echo "  reps exit=$?"
  : > "$OUT/k${K}.diag.log"
  for p in $(kubectl -n bigdata-lab get pods -l app=pekko-cdc-worker -o jsonpath='{range .items[*]}{.metadata.name}{"\n"}{end}'); do
    kubectl -n bigdata-lab logs "$p" --tail=8000 2>/dev/null \
      | grep -E "batch-shape (segments|commit|read)" >> "$OUT/k${K}.diag.log"
  done
  cp "results/p2lanes/k${K}/samples.json" "$OUT/k${K}.samples.json" 2>/dev/null
  echo "  diagnostics lines: $(wc -l < "$OUT/k${K}.diag.log")"
done

echo "=== restoring the unmodified ConfigMap ==="
patch_cm off
sleep 20
echo "P2SWEEP_DONE"

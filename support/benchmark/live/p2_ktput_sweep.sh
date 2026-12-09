#!/bin/bash
# Contrast for the ingress measurement: same table, same burst, only `sub-span-parallelism` varies.
#
# `p2_lanes.sh` sweeps the *snapshot* path, where K provably does not act (a flat curve - which is itself the
# finding: the four medians sit within 4.7% of each other). This script sweeps the path K is actually on:
# post-STREAMING ingestion, measured by `p2_ktput.py` as rows written to the source per second, rows visible in
# the target per second, per-transaction visibility latency, and two *structural* counts that do not depend on
# sampling - group-ledger rows per business row and instance-level Innodb row writes per business row.
#
# Usage: ./p2_ktput_sweep.sh 1 4 8      (K values, in the order you want them)
set -u
cd /tmp/flink-bench
source ./env.sh >/dev/null 2>&1
OUT=results/p2ktput
mkdir -p "$OUT"
chmod +x p2_ktput.py 2>/dev/null || true

patch_cm() {
  local K=$1
  kubectl -n bigdata-lab get cm pekko-cdc-worker-config -o json > /tmp/cm-ktput.json
  python3 - "$K" <<'PY'
import json, sys
K = sys.argv[1]
p = '/tmp/cm-ktput.json'
d = json.load(open(p))
s = d['data']['application-cdc-worker.conf']
lines = [l for l in s.split('\n') if 'sub-span-parallelism' not in l]
if K != 'off':
    anchor = '      coalesce-ack-batches ='
    if anchor not in s:
        raise SystemExit('ConfigMap layout changed: %r not found' % anchor)
    out = []
    for line in lines:
        out.append(line)
        if line.startswith(anchor):
            out.append('      sub-span-parallelism = %s' % K)
    lines = out
d['data']['application-cdc-worker.conf'] = '\n'.join(lines)
json.dump(d, open(p, 'w'))
print('  injected sub-span-parallelism=%s' % K)
PY
  kubectl apply -f /tmp/cm-ktput.json >/dev/null
  kubectl -n bigdata-lab patch deploy/pekko-cdc-worker --type=merge \
    -p '{"spec":{"strategy":{"type":"RollingUpdate","rollingUpdate":{"maxSurge":0,"maxUnavailable":2}}}}' >/dev/null
  kubectl -n bigdata-lab rollout restart deploy/pekko-cdc-worker >/dev/null
  kubectl -n bigdata-lab rollout status deploy/pekko-cdc-worker --timeout=420s
}

for K in "$@"; do
  echo "=== K=$K $(date +%H:%M:%S) ==="
  patch_cm "$K"
  sleep 20
  ./p2_ktput.py --lane "$K" --reps 3 --txns 60 --rows-per-tx 100 \
    --out "$OUT/k${K}.json" > "$OUT/k${K}.log" 2>&1
  echo "  exit=$?"
  grep -E "^  (e2e|=== K=)" "$OUT/k${K}.log" | tail -5
done

echo "=== restoring the unmodified ConfigMap ==="
patch_cm off
sleep 20
echo "KTputSWEEP_DONE"

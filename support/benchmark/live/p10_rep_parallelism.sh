#!/usr/bin/env bash
# P10 (parallelism half): re-measure the matched-parallelism snapshot claim.
#
# The paper's headline comparison is "snapshot leads Flink by 2.62x at parallelism=1 but only 1.16x at
# parallelism=4". That number came from one run each, and the 1.16x margin is small enough that a single
# sample cannot carry it. This script repeats exactly that pair — Flink at p1/p2/p4, Pekko unchanged —
# and leaves each repetition's JSON side by side.
#
# Deliberately separate from p10_rep_cluster.sh: that driver runs the recorded campaign scripts verbatim,
# which only contain p1. Mixing an added scenario into half the repetitions would make rep1 and rep3
# incomparable.
#
# Output: /tmp/flink-bench/results/p10p/<arm>-rep<k>/
set -uo pipefail
source /tmp/flink-bench/env.sh
cd /tmp/flink-bench || exit 1

REPS=${1:-3}
OUT=results/p10p
mkdir -p "$OUT"

if ! mkdir "$OUT/.lock" 2>/dev/null; then
  echo "FAIL: another p10p run holds $OUT/.lock"
  exit 1
fi
trap 'rmdir "$OUT/.lock" 2>/dev/null' EXIT

JM=$(kubectl -n bigdata-lab get pods -l app=flink-bench-jm -o jsonpath='{.items[0].metadata.name}')
[ -n "$JM" ] || { echo "FAIL: flink-bench JM not found"; exit 1; }

cancel_jobs() {
  for j in $(kubectl -n bigdata-lab exec "$JM" -- curl -s localhost:8081/jobs/overview 2>/dev/null \
      | python3 -c '
import json, sys
try:
    jobs = json.load(sys.stdin).get("jobs", [])
except Exception:
    jobs = []
print(" ".join(j["jid"] for j in jobs if j["state"] not in ("CANCELED", "FAILED", "FINISHED")))
' 2>/dev/null); do
    kubectl -n bigdata-lab exec "$JM" -- curl -s -X PATCH "localhost:8081/jobs/$j?mode=cancel" >/dev/null 2>&1
  done
  sleep 6
}

wait_running() {
  for _ in $(seq 1 120); do
    kubectl -n bigdata-lab exec "$JM" -- /opt/flink/bin/flink list 2>/dev/null | grep -q "(RUNNING)" && return 0
    sleep 2
  done
  return 1
}

{
  echo "date: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "node: $(hostname) cores=$(nproc)"
} >"$OUT/conditions.txt"

for rep in $(seq 1 "$REPS"); do
  echo "########## parallelism rep $rep/$REPS ##########"
  mkdir -p "$OUT/flink-rep$rep" "$OUT/pekko-rep$rep"
  echo "load_before rep $rep: $(uptime)" >>"$OUT/conditions.txt"

  # ---- Flink at p1, p2, p4. Fresh table and server-id range per parallelism, so the three runs are
  # independent snapshots rather than the same table re-scanned.
  for par in 1 2 4; do
    t="bench_p${par}_snap"
    echo "--- flink p$par ---"
    cancel_jobs
    ./reset_pair.sh "$t" >/dev/null 2>&1
    python3 bench.py seed --table "$t" --rows 128000 >/dev/null 2>&1
    ( python3 bench.py watch --table "${t}_mirror" --rows 128000 --timeout 1500 \
        --out "$OUT/flink-rep$rep/flink_snapshot_p${par}.json" >/dev/null 2>&1 ) &
    watch=$!
    # flink_job.sh hardcodes parallelism 1 via SET 'parallelism.default'; override per run.
    sed "s/^SET 'parallelism.default' = '1';/SET 'parallelism.default' = '$par';/" \
      /tmp/flink-bench/flink_job.sh > /tmp/flink-bench/flink_job_p${par}.sh
    chmod +x /tmp/flink-bench/flink_job_p${par}.sh
    ./flink_job_p${par}.sh "$t" "68${par}1-68${par}4" > "$OUT/flink-rep$rep/submit_p${par}.log" 2>&1
    wait $watch
    python3 -c "
import json
d = json.load(open('$OUT/flink-rep$rep/flink_snapshot_p${par}.json'))
print('  p${par}: complete=%ss first=%ss rows/s=%s' % (d['complete_seconds'], d['first_row_seconds'], d['rows_per_sec_total']))
" 2>/dev/null || echo "  p${par}: parse failed"
  done
  cancel_jobs

  # ---- Pekko, same table size, its own deployment unchanged (2 capture + 2 worker, 2+2 steps).
  echo "--- pekko ---"
  curl -fsS "${CDC_API}/api/v1/cdc-tasks?pageSize=100" 2>/dev/null | python3 -c '
import json, sys
try:
    tasks = json.load(sys.stdin).get("items", [])
except Exception:
    tasks = []
for t in tasks:
    if (t.get("table") or "").startswith("bench_p") and t.get("phase") not in ("CANCELED", "COMPLETED", "FAILED"):
        print(t.get("taskId") or "")
' 2>/dev/null | while read -r id; do
    [ -z "$id" ] || curl -fsS -X POST "${CDC_API}/api/v1/cdc-tasks/$id/cancel" -o /dev/null 2>/dev/null || true
  done
  sleep 6
  ./reset_pair.sh bench_pk_snap >/dev/null 2>&1
  python3 bench.py seed --table bench_pk_snap --rows 128000 >/dev/null 2>&1
  python3 bench.py pekko --mode snapshot --table bench_pk_snap --rows 128000 \
    --gen "p10p-$(date +%s)" --out "$OUT/pekko-rep$rep/pekko_snapshot.json" 2>&1 | tail -3
  echo "load_after rep $rep: $(uptime)" >>"$OUT/conditions.txt"
done

echo "P10P_DONE reps=$REPS"

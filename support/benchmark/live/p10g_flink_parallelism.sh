#!/usr/bin/env bash
# P10 (parallelism half, Flink only): how much of the gap is Flink's `parallelism.default`?
#
# The paper's older headline said "2.62x at parallelism=1 but only 1.16x at parallelism=4". That pair came
# from one run each, and the 1.16x margin is far too small to survive a single sample. This script repeats
# only the Flink side at p1 / p2 / p4 (the Pekko side has no parallelism knob for a single table: the
# deployment is 2 capture + 2 worker with 2+2 steps), so the three numbers differ in exactly one variable.
#
# Every run gets a fresh source+target pair and its own Debezium `server-id` range, so a repetition is an
# independent initial snapshot and not a second read of the same table.
#
# Output: /tmp/flink-bench/results/p10g/rep<k>_p<par>.json  (+ conditions.txt)
# Usage:  p10g_flink_parallelism.sh [reps]
set -uo pipefail
source /tmp/flink-bench/env.sh
cd /tmp/flink-bench || exit 1

REPS=${1:-3}
ROWS=${ROWS:-128000}
OUT=results/p10g
mkdir -p "$OUT"

if ! mkdir "$OUT/.lock" 2>/dev/null; then
  echo "FAIL: another p10g run holds $OUT/.lock"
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

{
  echo "date: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "node: $(hostname) cores=$(nproc)"
  echo "rows: $ROWS reps: $REPS"
  echo "flink image: $(kubectl -n bigdata-lab get deploy flink-bench-jm -o jsonpath='{.spec.template.spec.containers[0].image}')"
} >"$OUT/conditions.txt"

for rep in $(seq 1 "$REPS"); do
  for par in 1 2 4; do
    t="bench_p${par}_r${rep}"
    echo "########## rep $rep/$REPS parallelism $par table $t ##########"
    cancel_jobs
    ./reset_pair.sh "$t" >/dev/null 2>&1
    python3 bench.py seed --table "$t" --rows "$ROWS" >/dev/null 2>&1
    echo "  seeded $(MYSQL_PWD="$SRC_PASS" mysql -N -B -h "$SRC_HOST" -P "$SRC_PORT" -u "$SRC_USER" -D "$SRC_DB" \
      -e "SELECT COUNT(*) FROM \`$t\`" 2>/dev/null) rows"

    ( python3 bench.py watch --table "${t}_mirror" --rows "$ROWS" --timeout 900 \
        --out "$OUT/rep${rep}_p${par}.json" >/dev/null 2>&1 ) &
    watch=$!

    # flink_job.sh hardcodes parallelism 1 through SET 'parallelism.default'; override it per run.
    sed "s/^SET 'parallelism.default' = '1';/SET 'parallelism.default' = '$par';/" \
      /tmp/flink-bench/flink_job.sh > /tmp/flink-bench/flink_job_p${par}.sh
    chmod +x /tmp/flink-bench/flink_job_p${par}.sh
    echo "load: $(uptime)" >>"$OUT/conditions.txt"
    # `sql-client.sh -f` stays attached to the streaming job and never returns on its own, so the submit runs
    # in the background and the measurement waits on the target table. Killing the client afterwards also
    # cancels the job (attached mode), which is why the next iteration starts with cancel_jobs anyway.
    ./flink_job_p${par}.sh "$t" "6${rep}${par}1-6${rep}${par}4" > "$OUT/rep${rep}_p${par}.submit.log" 2>&1 &
    submit=$!
    wait $watch
    kill "$submit" 2>/dev/null
    sleep 2
    python3 - "$OUT/rep${rep}_p${par}.json" <<'PY'
import json, sys
try:
    d = json.load(open(sys.argv[1]))
    print("  complete=%ss first=%ss rows/s=%s" % (d["complete_seconds"], d["first_row_seconds"],
                                                  d["rows_per_sec_total"]))
except Exception as e:
    print("  parse failed: %s" % e)
PY
  done
done
cancel_jobs

python3 - "$OUT" <<'PY'
import glob, json, statistics, sys
rows = []
for path in sorted(glob.glob(sys.argv[1] + "/rep*_p*.json")):
    d = json.load(open(path))
    name = path.rsplit("/", 1)[-1].replace(".json", "")
    par = int(name.split("_p")[1])
    rows.append((par, d))
print("\n=== summary (complete_seconds) ===")
for par in (1, 2, 4):
    vals = [d["complete_seconds"] for p, d in rows if p == par]
    if vals:
        print("  p%d: median %.3fs [%.3f .. %.3f] n=%d" % (
            par, statistics.median(vals), min(vals), max(vals), len(vals)))
print("all samples:", [(p, round(d["complete_seconds"], 3)) for p, d in rows])
PY

echo "P10G_DONE reps=$REPS"

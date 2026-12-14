#!/usr/bin/env bash
# P10 (Pekko snapshot, corrected): measure bootstrap latency without queue contamination.
#
# Why this exists
# ---------------
# The campaign script registers and then waits up to 180 s for STREAMING. Two things made that
# measurement meaningless:
#
#   1. `snapshot-steps = 2` gates every new table, and the admission wait is **not logged at all**, so a
#      task sitting in `QUEUED` for 178 s looks identical to a task stuck forever.
#   2. The 180 s window therefore measured "queue wait + bootstrap". One repetition finished its
#      bootstrap in 1.6 s but spent 178 s queued, and was recorded as a timeout.
#
# This script separates the two phases: it waits until no benchmark task is live (so the slots are
# free), then registers, then samples the task's phase every 100 ms and reports
# `queued_s` (register -> SCANNING) and `bootstrap_s` (SCANNING -> STREAMING) separately.
#
# Usage: p10b_pekko_snapshot_clean.sh [repetitions]
set -uo pipefail
source /tmp/flink-bench/env.sh
cd /tmp/flink-bench || exit 1

REPS=${1:-3}
ROWS=${ROWS:-128000}
OUT=results/p10b
mkdir -p "$OUT"

if ! mkdir "$OUT/.lock" 2>/dev/null; then
  echo "FAIL: another p10b run holds $OUT/.lock"
  exit 1
fi
trap 'rmdir "$OUT/.lock" 2>/dev/null' EXIT

TGT() { MYSQL_PWD="$TGT_PASS" mysql -N -B -h "$TGT_HOST" -P "$TGT_PORT" -u "$TGT_USER" -D "$TGT_DB" -e "$1" 2>/dev/null; }
now_ms() { date +%s%3N; }

# Cancel every benchmark task and wait until the control plane reports none live. Without this the
# next registration queues behind the previous repetition and the number measures waiting, not work.
drain() {
  python3 - <<'PY' 2>/dev/null || true
import json, os, subprocess, time
base = os.environ.get("CDC_API", "http://127.0.0.1:31380")
def live():
    out = subprocess.run(["curl", "-s", "-m", "20", base + "/api/v1/cdc-tasks?pageSize=100"],
                         capture_output=True, text=True).stdout
    try:
        items = json.loads(out).get("items", [])
    except Exception:
        return []
    return [t for t in items
            if (t.get("table") or "").startswith("bench_")
            and t.get("phase") not in ("CANCELED", "COMPLETED", "FAILED")]
for t in live():
    tid = t.get("taskId")
    if tid:
        subprocess.run(["curl", "-s", "-m", "20", "-X", "POST",
                        base + "/api/v1/cdc-tasks/" + tid + "/cancel"], capture_output=True)
deadline = time.time() + 120
while time.time() < deadline:
    if not live():
        print("drained")
        break
    time.sleep(2)
else:
    print("WARN: tasks still live after 120s")
PY
}

{
  echo "date: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "node: $(hostname) cores=$(nproc)"
  echo "rows: $ROWS"
} >"$OUT/conditions.txt"

for rep in $(seq 1 "$REPS"); do
  echo "########## pekko snapshot rep $rep/$REPS ##########"
  echo "load_before rep $rep: $(uptime)" >>"$OUT/conditions.txt"
  drain

  ./reset_pair.sh bench_clean_snap >/dev/null 2>&1
  python3 bench.py seed --table bench_clean_snap --rows "$ROWS" >/dev/null 2>&1
  echo "  seeded $(TGT "SELECT COUNT(*) FROM bench_clean_snap_mirror" 2>/dev/null || echo 0) mirror rows (expect 0)"

  gen="p10b-$(date +%s)-$rep"
  reg_ms=$(now_ms)
  # `/batch` with an exact-match pattern: it is the endpoint the campaign already validated, and the
  # single-task POST takes a different schema.
  curl -s -m 30 -X POST "${CDC_API}/api/v1/cdc-tasks/batch" -H 'Content-Type: application/json' \
    -d "{\"captureId\":\"primary\",\"generation\":\"$gen\",\"tablePattern\":\"^bench_clean_snap$\",\"targetSuffix\":\"_mirror\"}" \
    >/dev/null 2>&1

  # Poll the phase and the target row count; record the three milestones separately.
  queued_s=""; scan_s=""; stream_s=""
  first_row_s=""
  deadline=$(( reg_ms + 600000 ))
  while [ "$(now_ms)" -lt "$deadline" ]; do
    phase=$(curl -s -m 10 "${CDC_API}/api/v1/cdc-tasks?pageSize=20" 2>/dev/null | python3 -c '
import json, sys
try:
    items = json.load(sys.stdin).get("items", [])
except Exception:
    items = []
rows = [t for t in items if (t.get("table") or "") == "bench_clean_snap"]
rows.sort(key=lambda t: t.get("observedAt") or 0, reverse=True)
print(rows[0].get("phase", "") if rows else "")
' 2>/dev/null)
    cnt=$(TGT "SELECT COUNT(*) FROM bench_clean_snap_mirror")
    ts=$(( $(now_ms) - reg_ms ))
    [ -z "$queued_s" ] && [ "$phase" = "SCANNING" ] && queued_s=$ts
    [ -z "$scan_s" ] && [ "$phase" = "REPLAYING" ] && scan_s=$ts
    [ -z "$first_row_s" ] && [ "${cnt:-0}" -gt 0 ] && first_row_s=$ts
    if [ "$phase" = "STREAMING" ]; then stream_s=$ts; break; fi
    sleep 0.1
  done

  echo "  rep $rep: queued=${queued_s:-?}ms scanning_to_replay=${scan_s:-?}ms first_row=${first_row_s:-?}ms to_streaming=${stream_s:-TIMEOUT}ms"
  echo "{\"rep\": $rep, \"rows\": $ROWS, \"queued_ms\": ${queued_s:-null}, \"first_row_ms\": ${first_row_s:-null}, \"to_streaming_ms\": ${stream_s:-null}}" \
    >"$OUT/pekko-snap-rep$rep.json"
  echo "load_after rep $rep: $(uptime)" >>"$OUT/conditions.txt"

  # Clean up this repetition's task before the next one, so rep N+1 never queues behind rep N.
  drain
done

echo "P10B_DONE reps=$REPS"

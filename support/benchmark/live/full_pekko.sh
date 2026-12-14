#!/usr/bin/env bash
# Full Pekko campaign: 128k snapshot, 5k burst, 20k stress. Fresh table per scenario,
# id-scoped counting only. Ledger is truncated first so every run starts from the same state.
set -uo pipefail
source /tmp/flink-bench/env.sh
cd /tmp/flink-bench
R=results/full
mkdir -p "$R"

# Cancel every live `bench_*` task. The first version of this helper wrote the JSON keys unquoted
# (`json.load(...).get(items,[])`, `t[table]`), so Python raised NameError on every call and nothing was
# ever cancelled — the shell ignored the traceback and the run continued with stale tables still
# STREAMING. With `snapshot-steps = 2` that silently starves later repetitions of table slots.
cancel_bench() {
  curl -fsS "${CDC_API:-http://127.0.0.1:31380}/api/v1/cdc-tasks?pageSize=100" 2>/dev/null | python3 -c '
import json, sys
try:
    tasks = json.load(sys.stdin).get("items", [])
except Exception:
    tasks = []
for t in tasks:
    table = t.get("table") or ""
    if table.startswith("bench_") and t.get("phase") not in ("CANCELED", "COMPLETED", "FAILED"):
        print(t.get("taskId") or "")
' | while read -r id; do
      [ -z "$id" ] || curl -fsS -X POST "${CDC_API:-http://127.0.0.1:31380}/api/v1/cdc-tasks/$id/cancel" -o /dev/null 2>/dev/null || true
    done
  # Cancellation is asynchronous; wait until the table slots are actually free instead of guessing.
  for _ in $(seq 1 20); do
    live=$(curl -fsS "${CDC_API:-http://127.0.0.1:31380}/api/v1/cdc-tasks?pageSize=100" 2>/dev/null | python3 -c '
import json, sys
try:
    tasks = json.load(sys.stdin).get("items", [])
except Exception:
    tasks = []
print(sum(1 for t in tasks if (t.get("table") or "").startswith("bench_")
          and t.get("phase") not in ("CANCELED", "COMPLETED", "FAILED")))
' 2>/dev/null || echo 0)
    [ "${live:-1}" = "0" ] && break
    sleep 2
  done
}

echo "=== truncate ledger to a known state ==="
MYSQL_PWD="$TGT_PASS" mysql -h "$TGT_HOST" -P "$TGT_PORT" -u "$TGT_USER" -D "$TGT_DB" \
  -e "TRUNCATE TABLE pekko_sync_cdc_group_ledger" 2>/dev/null && echo "ledger truncated"

echo "=== [P1] 128k snapshot ==="
cancel_bench
./reset_pair.sh bench_full_snap >/dev/null 2>&1
python3 bench.py seed --table bench_full_snap --rows 128000 > /dev/null 2>&1
python3 bench.py pekko --mode snapshot --table bench_full_snap --rows 128000 \
  --gen "full-snap-$(date +%s)" --out "$R/pekko_snapshot.json" 2>&1 | tail -6

echo "=== [P2] 5k burst (37 tx x 135, gap 5ms) ==="
cancel_bench
./reset_pair.sh bench_full_b5k >/dev/null 2>&1
python3 bench.py register --table bench_full_b5k --gen "full-b5k-$(date +%s)" --timeout 200 --out "$R/pekko_b5k_register.json" >/dev/null 2>&1
python3 bench.py burst --arm warmup --table bench_full_b5k --pod-label pekko-cdc \
  --txns 15 --rows-per-tx 135 --gap-ms 5 --id-base 900000 --timeout 90 --out "$R/pekko_b5k_warmup.json" >/dev/null 2>&1 || true
sleep 3
python3 bench.py burst --arm pekko --table bench_full_b5k --pod-label pekko-cdc \
  --txns 37 --rows-per-tx 135 --gap-ms 5 --id-base 9100000 --timeout 400 \
  --out "$R/pekko_burst5k.json" 2>&1 | tail -8

echo "=== [P3] 20k stress (148 tx x 135, gap 0) ==="
cancel_bench
./reset_pair.sh bench_full_st >/dev/null 2>&1
python3 bench.py register --table bench_full_st --gen "full-st-$(date +%s)" --timeout 200 --out "$R/pekko_st_register.json" >/dev/null 2>&1
python3 bench.py burst --arm warmup --table bench_full_st --pod-label pekko-cdc \
  --txns 15 --rows-per-tx 135 --gap-ms 5 --id-base 920000 --timeout 90 --out "$R/pekko_st_warmup.json" >/dev/null 2>&1 || true
sleep 3
python3 bench.py burst --arm pekko --table bench_full_st --pod-label pekko-cdc \
  --txns 148 --rows-per-tx 135 --gap-ms 0 --id-base 9300000 --timeout 400 \
  --out "$R/pekko_stress.json" 2>&1 | tail -8

echo "=== ledger size at end ==="
MYSQL_PWD="$TGT_PASS" mysql -N -B -h "$TGT_HOST" -P "$TGT_PORT" -u "$TGT_USER" -D "$TGT_DB" \
  -e "SELECT CONCAT(\"rows=\", COUNT(*)) FROM pekko_sync_cdc_group_ledger" 2>/dev/null
echo FULL_PEKKO_DONE

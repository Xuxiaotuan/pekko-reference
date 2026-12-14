#!/usr/bin/env bash
# Shared helpers for the chaos experiments (poison DDL, SIGKILL, cold tables, dynamic add).
#
# The control API caps `pageSize` at 100; asking for more returns INVALID_PAGE. Paging is asymmetric:
# the REQUEST parameter is `after`, the RESPONSE field carrying the next cursor is `nextAfter`. Send
# `nextAfter=` as a request parameter and it is silently ignored, so every call returns the same first
# page and a naive drain loop spins forever (it looks like a hang, not an error). Everything here
# therefore uses `after=` and drains until `nextAfter` is absent.
source /tmp/flink-bench/env.sh 2>/dev/null || true

SRC() { MYSQL_PWD="$SRC_PASS" mysql -N -B -h "$SRC_HOST" -P "$SRC_PORT" -u "$SRC_USER" -D "$SRC_DB" -e "$1" 2>/dev/null; }
TGT() { MYSQL_PWD="$TGT_PASS" mysql -N -B -h "$TGT_HOST" -P "$TGT_PORT" -u "$TGT_USER" -D "$TGT_DB" -e "$1" 2>/dev/null; }
API() { curl -s -m 30 "$@"; }

# Emits "table<TAB>phase" for every task, sending `after=` until the response has no `nextAfter`.
all_tasks() {
  python3 - <<'PY'
import json, os, subprocess
base = os.environ.get("CDC_API", "http://127.0.0.1:31380")
after = None
seen = 0
while True:
    url = f"{base}/api/v1/cdc-tasks?pageSize=100"
    if after:
        url += f"&after={after}"
    out = subprocess.run(["curl", "-s", "-m", "20", url], capture_output=True, text=True).stdout
    try:
        d = json.loads(out)
    except Exception:
        break
    items = d.get("items") or []
    for t in items:
        print(f"{t.get('table','')}\t{t.get('phase','')}")
    seen += len(items)
    after = d.get("nextAfter")
    if not after or not items or seen > 60000:
        break
PY
}

# Phase of the newest RUNNING task for a table.
#
# A table name is reused across runs and cancelled rows are never deleted, so a plain "first row for
# this table" lookup returns a stale `CANCELED` and every wait loop times out while the task it cares
# about is already streaming. Ordering by `observedAt` with RUNNING first is what makes the poll
# idempotent across repeated experiments on the same table.
phase_of() {
  python3 - "$1" <<'PY'
import json, os, subprocess, sys
table = sys.argv[1]
base = os.environ.get("CDC_API", "http://127.0.0.1:31380")
items, after = [], None
while True:
    url = f"{base}/api/v1/cdc-tasks?pageSize=100"
    if after:
        url += f"&after={after}"
    out = subprocess.run(["curl", "-s", "-m", "20", url], capture_output=True, text=True).stdout
    try:
        d = json.loads(out)
    except Exception:
        break
    page = d.get("items") or []
    items += page
    after = d.get("nextAfter")
    if not after or not page:
        break
rows = [i for i in items if i.get("table") == table]
running = [i for i in rows if i.get("desiredState") == "RUNNING"]
pool = running or rows
pool.sort(key=lambda i: (i.get("observedAt") or 0), reverse=True)
print(pool[0].get("phase", "") if pool else "")
PY
}

task_id_of() {
  python3 - "$1" <<'PY'
import json, os, subprocess, sys
target = sys.argv[1]
base = os.environ.get("CDC_API", "http://127.0.0.1:31380")
after = None
while True:
    url = f"{base}/api/v1/cdc-tasks?pageSize=100"
    if after:
        url += f"&after={after}"
    out = subprocess.run(["curl", "-s", "-m", "20", url], capture_output=True, text=True).stdout
    try:
        d = json.loads(out)
    except Exception:
        break
    items = d.get("items") or []
    for t in items:
        if t.get("table") == target:
            print(t.get("taskId"))
            raise SystemExit(0)
    after = d.get("nextAfter")
    if not after or not items:
        break
PY
}

# Cancels every non-canceled benchmark task (tables starting with bench_).
cancel_bench() {
  python3 - <<'PY'
import json, os, subprocess
base = os.environ.get("CDC_API", "http://127.0.0.1:31380")
after = None
ids = []
while True:
    url = f"{base}/api/v1/cdc-tasks?pageSize=100"
    if after:
        url += f"&after={after}"
    out = subprocess.run(["curl", "-s", "-m", "20", url], capture_output=True, text=True).stdout
    try:
        d = json.loads(out)
    except Exception:
        break
    items = d.get("items") or []
    for t in items:
        if str(t.get("table", "")).startswith("bench_") and t.get("phase") not in ("CANCELED",):
            ids.append(t.get("taskId"))
    after = d.get("nextAfter")
    if not after or not items:
        break
for i in ids:
    if i:
        subprocess.run(["curl", "-s", "-m", "20", "-X", "POST",
                        f"{base}/api/v1/cdc-tasks/{i}/cancel", "-o", "/dev/null"], check=False)
print(f"canceled {len(ids)} bench task(s)")
PY
}

make_table() {
  # The platform requires the target mirror to exist before bootstrap; creating only the source leaves the
  # task in PAUSED/unclassified_failure "bootstrap target table not found".
  local ddl="DROP TABLE IF EXISTS \`$1\`; CREATE TABLE \`$1\` (id BIGINT NOT NULL, grp INT NOT NULL, payload VARCHAR(256) NOT NULL, sent_ms BIGINT NOT NULL, PRIMARY KEY(id)) ENGINE=InnoDB"
  SRC "$ddl"
  TGT "DROP TABLE IF EXISTS \`$1_mirror\`; CREATE TABLE \`$1_mirror\` (id BIGINT NOT NULL, grp INT NOT NULL, payload VARCHAR(256) NOT NULL, sent_ms BIGINT NOT NULL, PRIMARY KEY(id)) ENGINE=InnoDB"
}

register_pattern() {
  API -X POST http://127.0.0.1:31380/api/v1/cdc-tasks/batch \
    -H 'Content-Type: application/json' \
    -d "{\"captureId\":\"primary\",\"generation\":\"$2\",\"tablePattern\":\"$1\",\"targetSuffix\":\"_mirror\"}" \
  | python3 -c "import sys,json;d=json.load(sys.stdin);print('submitted',d.get('submitted'),'created',d.get('created'))" 2>/dev/null || echo "register failed"
}

wait_phase() {
  local t="$1" want="$2" lim="${3:-180}" i p
  for i in $(seq 1 "$lim"); do
    p=$(phase_of "$t")
    [ "$p" = "$want" ] && { echo "  $t -> $want after ${i}s"; return 0; }
    sleep 1
  done
  echo "  $t TIMEOUT waiting for $want (last=$p)"
  return 1
}

worker_restarts() {
  kubectl -n bigdata-lab get pods -l app=pekko-cdc-worker -o json | python3 -c "
import json,sys
for i in json.load(sys.stdin)['items']:
    print(i['metadata']['name'], i['status']['containerStatuses'][0]['restartCount'])"
}

worker_entities() {
  for p in $(kubectl -n bigdata-lab get pods -l app=pekko-cdc-worker -o name); do
    kubectl -n bigdata-lab exec "$p" -- curl -s -m 5 http://127.0.0.1:9090/metrics 2>/dev/null \
      | grep '^cdc_worker_active_entities' | sed "s|^|$(basename $p) |"
  done
}

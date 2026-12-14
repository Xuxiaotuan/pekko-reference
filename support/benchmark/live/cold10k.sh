#!/bin/bash
# 10,000-table catalog on the physical cluster.
#
# What this measures, and what it does not
# ---------------------------------------
# The claim being tested is "10,000 tables are catalogued and addressable while only a handful are
# materialised". That claim is about *control plane* scale, so that is what is measured:
#
#   * time to create 10,000 source tables and 10,000 target mirrors,
#   * time for one batch registration (one regex) to expand into 10,000 accepted tasks,
#   * how fast the task API still answers when the catalog holds 10,000 rows,
#   * how many tasks actually hold a running bootstrap (the admission limit is
#     `snapshot-steps + tail-steps` per pod, so the rest are *queued and not materialised* - which is
#     exactly the cold-table condition), and the worker's resident set while that is true,
#   * cold -> hot latency on the tables that do start.
#
# It does NOT measure Actor passivation. That is the controlled suite `NICHE-BENCH-1`, which owns the
# ActorSystem and can count materialised entities directly, and which sets a 250 ms passivation window;
# this deployment's catalog config says `passivate-idle-entity-after = 30m`, so a streaming table here
# would not passivate within any run I can afford. Reporting the two separately, never mixed.
#
# Usage: ./cold10k.sh [tables] [outdir]
set -u
cd /tmp/flink-bench
source ./env.sh >/dev/null 2>&1

N=${1:-10000}
OUT=${2:-results/cold10k}
PREFIX=${PREFIX:-cold}
mkdir -p "$OUT"

SRC() { MYSQL_PWD="$SRC_PASS" mysql -N -B -h "$SRC_HOST" -P "$SRC_PORT" -u "$SRC_USER" -D "$SRC_DB" -e "$1"; }
TGT() { MYSQL_PWD="$TGT_PASS" mysql -N -B -h "$TGT_HOST" -P "$TGT_PORT" -u "$TGT_USER" -D "$TGT_DB" -e "$1"; }
# The task catalog and the phase histogram live in the state domain, not on the target: since the 2026-12-11
# split `L/J/D` have their own instance, and reading `pekko_cdc_tasks_v1` from TGT now fails with an empty
# result - which would look like "every task vanished" rather than "wrong endpoint".
STATE() { MYSQL_PWD="$STATE_PASS" mysql -N -B -h "$STATE_HOST" -P "$STATE_PORT" -u "$STATE_USER" -D "$STATE_DB" -e "$1"; }
SRC_RAW() { MYSQL_PWD="$SRC_PASS" mysql -h "$SRC_HOST" -P "$SRC_PORT" -u "$SRC_USER" -D "$SRC_DB" "$@"; }
TGT_RAW() { MYSQL_PWD="$TGT_PASS" mysql -h "$TGT_HOST" -P "$TGT_PORT" -u "$TGT_USER" -D "$TGT_DB" "$@"; }

ddl() { # $1 = suffix
  local suffix=$1 i
  for ((i = 0; i < N; i++)); do
    printf 'CREATE TABLE IF NOT EXISTS %s_%05d%s (id BIGINT NOT NULL, payload VARCHAR(64) NOT NULL, PRIMARY KEY(id)) ENGINE=InnoDB;\n' \
      "$PREFIX" "$i" "$suffix"
  done
}

heap_mb() { # resident set of the worker JVMs, summed, in MiB
  local total=0 v
  for p in $(kubectl -n "$NS" get pods -l app=pekko-cdc-worker -o jsonpath='{range .items[*]}{.metadata.name}{"\n"}{end}'); do
    v=$(kubectl -n "$NS" exec "$p" -- sh -c "awk '/VmRSS/{print \$2}' /proc/1/status" 2>/dev/null | tr -d '\r')
    total=$((total + ${v:-0}))
  done
  echo $((total / 1024))
}

phase_histogram() {
  STATE "SELECT phase, COUNT(*) FROM pekko_cdc_tasks_v1 WHERE table_name LIKE '${PREFIX}\\_%' GROUP BY phase ORDER BY 2 DESC" \
    | awk '{printf "%s=%s ", $1, $2} END {print ""}'
}

api_latency() { # median ms over 10 pages of the public list endpoint
  python3 - <<'PY'
import json, time, urllib.request
ts = []
for _ in range(10):
    t0 = time.time()
    with urllib.request.urlopen("http://127.0.0.1:31380/api/v1/cdc-tasks?pageSize=100", timeout=60) as r:
        json.loads(r.read())
    ts.append((time.time() - t0) * 1000)
ts.sort()
print(f"{ts[len(ts)//2]:.0f}")
PY
}

echo "=== [cold10k] creating ${N} source tables and ${N} target mirrors ==="
t0=$(date +%s)
ddl "" | SRC_RAW >/dev/null 2>&1
t1=$(date +%s)
ddl "_mirror" | TGT_RAW >/dev/null 2>&1
t2=$(date +%s)
src_n=$(SRC "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$SRC_DB' AND table_name REGEXP '^${PREFIX}_[0-9]{5}$'")
tgt_n=$(TGT "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$TGT_DB' AND table_name REGEXP '^${PREFIX}_[0-9]{5}_mirror$'")
echo "  source DDL: $((t1 - t0))s ($src_n tables)   target DDL: $((t2 - t1))s ($tgt_n tables)"
echo "  heap before registration: $(heap_mb) MiB   api list latency: $(api_latency) ms"
echo "  catalog rows before: $(STATE "SELECT COUNT(*) FROM pekko_cdc_tasks_v1")"

echo "=== [cold10k] one batch registration, regex ^${PREFIX}_[0-9]{5}\$ ==="
reg0=$(date +%s%3N)
resp=$(curl -s -m 3600 -X POST "$CDC_API/api/v1/cdc-tasks/batch" -H 'Content-Type: application/json' \
  -d "{\"captureId\":\"primary\",\"generation\":\"cold10k-$(date +%s)\",\"tablePattern\":\"^${PREFIX}_[0-9]{5}$\",\"targetSuffix\":\"_mirror\"}")
reg1=$(date +%s%3N)
printf '%s' "$resp" > "$OUT/accept.json"
python3 - "$OUT/accept.json" <<'PY'
import json, sys
try:
    d = json.load(open(sys.argv[1]))
    print("  api accept: submitted=%s created=%s skippedNoPk=%s"
          % (d.get("submitted"), d.get("created"), len(d.get("skippedNoPrimaryKey") or [])))
except Exception as exc:
    print("  api response unparseable: %s" % exc)
PY
echo "  wall clock for the accept call: $(( (reg1 - reg0) / 1000 ))s"
echo "  catalog rows after: $(STATE "SELECT COUNT(*) FROM pekko_cdc_tasks_v1")   api list latency: $(api_latency) ms"

echo "=== [cold10k] bounded observation window (admission paces the bootstraps) ==="
for k in $(seq 1 10); do
  echo "  t=+$((k * 30))s heap=$(heap_mb)MiB $(phase_histogram)"
  sleep 30
done

echo "=== [cold10k] cold -> hot on up to 100 tables that reached STREAMING ==="
: > "$OUT/activation.tsv"
mapfile -t HOT < <(STATE "SELECT table_name FROM pekko_cdc_tasks_v1 WHERE table_name LIKE '${PREFIX}\\_%' AND phase='STREAMING' LIMIT 100")
echo "  sampled ${#HOT[@]} streaming table(s)"
for t in "${HOT[@]}"; do
  before=$(TGT "SELECT COUNT(*) FROM ${t}_mirror")
  start=$(date +%s%3N)
  SRC "INSERT INTO $t (id,payload) VALUES (1,'warm')" >/dev/null 2>&1
  lat=""
  for _ in $(seq 1 40); do
    now=$(TGT "SELECT COUNT(*) FROM ${t}_mirror")
    if [ "${now:-0}" -gt "${before:-0}" ]; then lat=$(( $(date +%s%3N) - start )); break; fi
    sleep 0.5
  done
  printf '%s\t%s\n' "$t" "${lat:-timeout}" >> "$OUT/activation.tsv"
done
python3 - "$OUT/activation.tsv" <<'PY'
import sys
rows = [l.split() for l in open(sys.argv[1]) if l.strip()]
ok = sorted(int(r[1]) for r in rows if r[1] != "timeout")
tout = [r[0] for r in rows if r[1] == "timeout"]
def pct(xs, p):
    return xs[min(len(xs) - 1, int(round(p * (len(xs) - 1))))] if xs else None
if ok:
    print(f"  cold->hot n={len(ok)} min={ok[0]}ms p50={pct(ok,0.5)}ms p99={pct(ok,0.99)}ms max={ok[-1]}ms")
else:
    print("  cold->hot: no activation completed")
if tout:
    print(f"  timed out: {len(tout)} -> {tout[:5]}")
PY

echo "  heap after: $(heap_mb) MiB"
echo "  final: $(phase_histogram)"
echo "COLD10K_DONE"

#!/bin/bash
# 10,000-table catalog on the physical cluster.
#
# What this measures, and what it does not
# ---------------------------------------
# It measures the *control plane* at 10,000 tables: how long 10,000 source/target table pairs take to
# exist, how long the public batch API takes to accept a single regex that expands to 10,000 tasks, how
# the per-pod admission limiter paces them, and what the worker's resident footprint does while they
# drain. It does NOT measure Actor Passivation - that is the controlled suite (NICHE-BENCH-1), which can
# count materialised entities directly because it owns the ActorSystem. Reported separately, never mixed.
#
# Usage: ./cold10k.sh [tables] [outdir]
set -u
cd /tmp/flink-bench
source ./env.sh >/dev/null 2>&1

N=${1:-10000}
OUT=${2:-results/cold10k}
PREFIX=${PREFIX:-cold}
mkdir -p "$OUT"

SRC() { mysql -N -B -h "$SRC_HOST" -P "$SRC_PORT" -u "$SRC_USER" -p"$SRC_PASS" -D "$SRC_DB" "$@"; }
TGT() { mysql -N -B -h "$TGT_HOST" -P "$TGT_PORT" -u "$TGT_USER" -p"$TGT_PASS" -D "$TGT_DB" "$@"; }
SRC_RAW() { mysql -h "$SRC_HOST" -P "$SRC_PORT" -u "$SRC_USER" -p"$SRC_PASS" -D "$SRC_DB" "$@"; }
TGT_RAW() { mysql -h "$TGT_HOST" -P "$TGT_PORT" -u "$TGT_USER" -p"$TGT_PASS" -D "$TGT_DB" "$@"; }

ddl() { # $1 = suffix, $2 = include-if-not-exists
  local suffix=$1
  local i
  for ((i = 0; i < N; i++)); do
    printf 'CREATE TABLE IF NOT EXISTS %s_%05d%s (id BIGINT NOT NULL, payload VARCHAR(64) NOT NULL, PRIMARY KEY(id)) ENGINE=InnoDB;\n' "$PREFIX" "$i" "$suffix"
  done
}

heap_mb() { # resident set size of the worker JVM, in MiB, summed over the two pods
  local total=0 v
  for p in $(kubectl -n "$NS" get pods -l app=pekko-cdc-worker -o jsonpath='{range .items[*]}{.metadata.name}{"\n"}{end}'); do
    v=$(kubectl -n "$NS" exec "$p" -- sh -c "awk '/VmRSS/{print \$2}' /proc/1/status" 2>/dev/null | tr -d '\r')
    total=$((total + ${v:-0}))
  done
  echo $((total / 1024))
}

phase_histogram() {
  TGT "SELECT phase, COUNT(*) FROM pekko_cdc_tasks_v1 WHERE table_name LIKE '${PREFIX}\\_%' GROUP BY phase ORDER BY 2 DESC" \
    | awk '{printf "%s=%s ", $1, $2} END {print ""}'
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
echo "  heap before registration: $(heap_mb) MiB"

echo "=== [cold10k] one batch registration, regex ^${PREFIX}_[0-9]{5}\$ ==="
reg0=$(date +%s)
resp=$(curl -s -m 1800 -X POST "$CDC_API/api/v1/cdc-tasks/batch" -H 'Content-Type: application/json' \
  -d "{\"captureId\":\"primary\",\"generation\":\"cold10k-$(date +%s)\",\"tablePattern\":\"^${PREFIX}_[0-9]{5}$\",\"targetSuffix\":\"_mirror\"}")
reg1=$(date +%s)
submitted=$(printf '%s' "$resp" | python3 -c 'import json,sys
try: print(json.load(sys.stdin).get("submitted"))
except Exception: print("?")')
created=$(printf '%s' "$resp" | python3 -c 'import json,sys
try: print(json.load(sys.stdin).get("created"))
except Exception: print("?")')
echo "  api accept: $((reg1 - reg0))s submitted=$submitted created=$created"

echo "=== [cold10k] drain (per-pod admission paces the bootstraps) ==="
for k in $(seq 1 20); do
  echo "  t=+$((k * 30))s heap=$(heap_mb)MiB $(phase_histogram)"
  streaming=$(TGT "SELECT COUNT(*) FROM pekko_cdc_tasks_v1 WHERE table_name LIKE '${PREFIX}\\_%' AND phase='STREAMING'")
  if [ "${streaming:-0}" -ge "$N" ]; then
    echo "  all ${N} STREAMING at t=+$((k * 30))s"
    break
  fi
  sleep 30
done

echo "=== [cold10k] cold -> hot on 100 sampled tables ==="
: > "$OUT/activation.tsv"
for ((i = 0; i < N; i += N / 100)); do
  t=$(printf '%s_%05d' "$PREFIX" "$i")
  before=$(TGT "SELECT COUNT(*) FROM ${t}_mirror")
  start=$(date +%s%3N)
  SRC "INSERT INTO $t (id,payload) VALUES (1,'warm')" >/dev/null 2>&1
  lat=""
  for _ in $(seq 1 60); do
    now=$(TGT "SELECT COUNT(*) FROM ${t}_mirror")
    if [ "${now:-0}" -gt "${before:-0}" ]; then
      lat=$(( $(date +%s%3N) - start ))
      break
    fi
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
echo "COLD10K_DONE"

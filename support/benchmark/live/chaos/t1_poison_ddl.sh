#!/usr/bin/env bash
# Experiment 1: poison DDL blast radius.
#
# N healthy tables + 1 poison table, all streaming. Then narrow the poison table's payload column and write
# values that no longer fit. Expected: the poison table stops at its change boundary while every healthy table
# keeps streaming with zero restarts.
#
# Table names carry a per-run suffix. Re-registering a table name that was subscribed before hits a capture-side
# state issue (a consumer row whose journal floor was already reclaimed by log GC answers
# "capture proof references a missing frame"), so the suffix keeps the experiment isolated from history.
# That issue is reported separately; it is not hidden by this choice.
set -uo pipefail
source /tmp/flink-bench/bench_lib.sh

R=/tmp/flink-bench/results/chaos; mkdir -p "$R"
RUN="p$(date +%s)"
GEN="poison-$RUN"
N="${1:-5}"

echo "=== clean slate (run=$RUN) ==="
for i in $(seq 1 $N); do
  TGT "DROP TABLE IF EXISTS bench_poison${RUN}_h${i}_mirror"
  SRC "DROP TABLE IF EXISTS bench_poison${RUN}_h$i"
  make_table "bench_poison${RUN}_h$i"
done
TGT "DROP TABLE IF EXISTS bench_poison${RUN}_bad_mirror"
SRC "DROP TABLE IF EXISTS bench_poison${RUN}_bad"
make_table "bench_poison${RUN}_bad"
echo "created $((N+1)) table pairs"

echo "=== register ==="
register_pattern "^bench_poison${RUN}_.*$" "$GEN"

echo "=== wait for STREAMING (up to 240s) ==="
for s in $(seq 1 48); do
  sleep 5
  ST=$(all_tasks | grep "bench_poison${RUN}_" | awk -F'\t' '$2=="STREAMING"' | wc -l)
  echo "  t+$((s*5))s streaming=$ST/$((N+1))"
  [ "$ST" -ge $((N+1)) ] && break
done
N_H=$(all_tasks | grep "bench_poison${RUN}_h" | awk -F'\t' '$2=="STREAMING"' | wc -l)
BAD=$(all_tasks | grep "bench_poison${RUN}_bad" | awk -F'\t' '$2=="STREAMING"' | wc -l)
echo "OBSERVED streaming_healthy=$N_H poison=$BAD (requested $N+1)"
echo "run=$RUN requested=$N streaming_healthy=$N_H streaming_poison=$BAD" > "$R/poison_observed.txt"
if [ "${BAD:-0}" -eq 0 ]; then
  echo "POISON TABLE NEVER STREAMED — aborting"; echo POISON_ABORTED; exit 1
fi

echo "=== baseline writes (10 rounds) ==="
base=$((40000000 + RANDOM % 500000))
for r in $(seq 1 10); do
  for i in $(seq 1 $N); do
    SRC "INSERT INTO bench_poison${RUN}_h$i VALUES ($base+$r, $r, 'v$r', UNIX_TIMESTAMP()*1000)" >/dev/null 2>&1 || true
  done
  SRC "INSERT INTO bench_poison${RUN}_bad VALUES ($base+$r, $r, 'v$r', UNIX_TIMESTAMP()*1000)" >/dev/null 2>&1 || true
  sleep 0.2
done
sleep 6
H_BEFORE=0
for i in $(seq 1 $N); do
  c=$(TGT "SELECT COUNT(*) FROM bench_poison${RUN}_h${i}_mirror"); H_BEFORE=$((H_BEFORE + ${c:-0}))
done
B_BEFORE=$(TGT "SELECT COUNT(*) FROM bench_poison${RUN}_bad_mirror")
echo "rows before: healthy_total=$H_BEFORE poison=${B_BEFORE:-0}"

worker_restarts > "$R/poison_restarts_before.txt"
echo "worker restarts before:"; cat "$R/poison_restarts_before.txt"

echo "=== inject poison DDL ==="
SRC "ALTER TABLE bench_poison${RUN}_bad MODIFY COLUMN payload VARCHAR(4) NOT NULL" && echo "DDL applied"
for r in $(seq 11 25); do
  SRC "INSERT INTO bench_poison${RUN}_bad VALUES ($base+$r, $r, 'this-payload-is-way-too-long', UNIX_TIMESTAMP()*1000)" >/dev/null 2>&1 || true
  sleep 0.3
done

echo "=== observe poison table ==="
for s in $(seq 1 8); do
  sleep 5
  echo "  t+$((s*5))s poison_phase=$(phase_of bench_poison${RUN}_bad)"
done

echo "=== keep writing healthy tables through the poison ==="
for r in $(seq 26 50); do
  for i in $(seq 1 $N); do
    SRC "INSERT INTO bench_poison${RUN}_h$i VALUES ($base+$r, $r, 'v$r', UNIX_TIMESTAMP()*1000)" >/dev/null 2>&1 || true
  done
  sleep 0.2
done
sleep 8

echo "=== verdict ==="
H_AFTER=0; ADVANCED=0
for i in $(seq 1 $N); do
  c=$(TGT "SELECT COUNT(*) FROM bench_poison${RUN}_h${i}_mirror"); c=${c:-0}
  H_AFTER=$((H_AFTER + c))
  [ "$c" -gt 0 ] && ADVANCED=$((ADVANCED + 1))
done
echo "healthy rows: before=$H_BEFORE after=$H_AFTER"
echo "healthy tables with data in target: $ADVANCED / $N"
echo "poison phase: $(phase_of bench_poison${RUN}_bad)  poison rows: $(TGT "SELECT COUNT(*) FROM bench_poison${RUN}_bad_mirror")"

worker_restarts > "$R/poison_restarts_after.txt"
echo "=== worker restart delta ==="
if diff -q "$R/poison_restarts_before.txt" "$R/poison_restarts_after.txt" >/dev/null; then
  echo "ZERO WORKER RESTARTS"
else
  diff "$R/poison_restarts_before.txt" "$R/poison_restarts_after.txt" || true
fi
echo POISON_DONE

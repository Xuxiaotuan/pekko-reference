#!/usr/bin/env bash
# Run the proven poison-DDL script for the remaining repetitions, sequentially.
# Repetition 1 was produced by the same script; this driver only adds 2 and 3 so the three samples share
# one code path and one observation cadence. Each repetition is ~12 min because every tick performs six
# mirror counts plus four Flink REST reads, and each is a `kubectl exec` round trip.
set -uo pipefail
cd /tmp/flink-bench || exit 1
source /tmp/flink-bench/env.sh
mkdir -p results/p9rep
for r in "${@:-2 3}"; do
  echo "########## poison rep $r/3 ##########"
  ./p9_1_flink_poison.sh >"results/p9rep/run-$r.log" 2>&1
  echo "--- rep $r exit=$? ---"
  sleep 15
done
echo P9_ALL_DONE

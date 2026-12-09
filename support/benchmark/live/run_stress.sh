#!/usr/bin/env bash
# Stress burst: 19,980 rows in 148 transactions with no inter-transaction gap.
# Usage: run_stress.sh <arm> <table> <pod-label> <out>
set -euo pipefail
source /tmp/flink-bench/env.sh
cd /tmp/flink-bench

ARM="${1:?arm}"
TABLE="${2:?table}"
LABEL="${3:?pod label}"
OUT="${4:?output file}"

BASE="${ID_BASE:-5000000}"

python3 bench.py burst --arm "$ARM" --table "$TABLE" --pod-label "$LABEL" \
  --txns 148 --rows-per-tx 135 --gap-ms 0 --id-base "$BASE" --timeout 300 \
  --out "$OUT"
echo STRESS_DONE

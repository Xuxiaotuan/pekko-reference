#!/usr/bin/env bash
# Interleaved A/B runner ("ABBA") for the Pekko-vs-Flink single-table comparison.
#
# The problem this solves: on a shared node with one `cpu 1 / 1 GiB` MySQL serving the control plane, two
# consecutive runs of the *same* binary were measured at 1,416 and 2,432 rows/s (1.72x). A "run A three times,
# then run B three times" campaign therefore measures the host's mood, not the difference between A and B.
#
# ABBA alternates the arms so any drift is shared: A B B A A B B A ... and reports the median of each arm plus
# the per-pair ratio, which is the quantity the comparison is actually about.
#
# Usage:
#   ./abba.sh <rounds> <armA-script> <armB-script>
#
# Each arm script receives one argument (the round number) and must print a single line:
#   RESULT label=<name> e2e=<rows/s> p50=<ms> p95=<ms>
set -euo pipefail
cd "$(dirname "$0")"

ROUNDS="${1:?rounds}"
A="${2:?arm A script}"
B="${3:?arm B script}"

OUT="results/abba-$(date +%Y%m%d-%H%M%S)"
mkdir -p "$OUT"

run_arm() {
  local tag="$1" script="$2" round="$3"
  local line
  line="$("$script" "$round" | grep -E '^RESULT ' | tail -1)"
  echo "$line" | sed "s/^RESULT /round=$round arm=$tag /" | tee -a "$OUT/samples.txt"
}

for r in $(seq 1 "$ROUNDS"); do
  # Alternating order inside each round; the outer swap removes the "whoever runs first is cold" bias.
  if [ $((r % 2)) -eq 1 ]; then
    run_arm A "$A" "$r"
    run_arm B "$B" "$r"
  else
    run_arm B "$B" "$r"
    run_arm A "$A" "$r"
  fi
done

python3 - "$OUT/samples.txt" <<'PY'
import re, statistics, sys, collections

rows = collections.defaultdict(list)
pairs = collections.defaultdict(dict)
for line in open(sys.argv[1]):
    d = dict(re.findall(r'(\w+)=([\w.\-]+)', line))
    if "arm" not in d or "e2e" not in d:
        continue
    rows[d["arm"]].append(float(d["e2e"]))
    pairs[d["round"]][d["arm"]] = float(d["e2e"])

print("\narm    n  median   min    max")
for arm in sorted(rows):
    xs = rows[arm]
    print(f"{arm:<5} {len(xs):>2} {statistics.median(xs):>7.0f} {min(xs):>6.0f} {max(xs):>6.0f}")

ratios = [v["A"] / v["B"] for v in pairs.values() if "A" in v and "B" in v and v["B"]]
if ratios:
    print(f"\nper-round A/B ratio: {[round(r, 3) for r in ratios]}")
    print(f"median A/B ratio   : {statistics.median(ratios):.3f}")
    print("\nA ratio > 1 means arm A is faster. Report the median ratio, not a single pair: the")
    print("point of interleaving is that host drift cancels inside every round.")
PY

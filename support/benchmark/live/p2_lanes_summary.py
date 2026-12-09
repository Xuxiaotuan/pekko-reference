#!/usr/bin/env python3
"""Summarise the K-lane sweep: median and range of snapshot completion per K.

What this curve can and cannot show
-----------------------------------
Each repetition seeds 128,000 rows, registers the table and times the *snapshot* through to `STREAMING`.
`sub-span-parallelism` (K) governs the **incremental** write path - K primary-key lanes inside one TableActor -
and it is not on the snapshot path at all. So the correct expectation is that this curve is flat, and the test
is whether it is flat *for the right reason*: the medians should agree within their own spread.

The interesting quantities that K does move are ingestion rate and per-transaction visibility latency after
streaming, which `p2_ktput.py` measures separately. Keeping the two apart is the point: a single number that
mixes them would let either claim borrow the other's evidence.

Usage: ./p2_lanes_summary.py results/p2lanes
"""
from __future__ import annotations

import glob
import json
import os
import statistics
import sys


def load(path: str) -> dict:
    try:
        d = json.load(open(path))
    except Exception:
        return {}
    if isinstance(d, list):  # p10b writes a list of samples, one dict per repetition
        return {"samples": d}
    return d


def main(root: str) -> int:
    print(f"{'K':>2} {'n':>3} {'median':>8} {'min':>8} {'max':>8}  reps")
    for k in (1, 2, 4, 8):
        d = os.path.join(root, f"k{k}")
        vals, per_rep = [], []
        # Only the per-repetition files. `samples.json` is a concatenation of the same data, so reading both
        # doubles every sample and, worse, makes `n` look twice as large as the number of runs actually done.
        for f in sorted(glob.glob(os.path.join(d, "pekko-snap-rep*.json"))):
            doc = load(f)
            samples = doc.get("samples") or [doc]
            for s in samples:
                if not isinstance(s, dict):
                    continue
                v = s.get("rows_complete_s")
                if isinstance(v, (int, float)) and v > 0:
                    vals.append(float(v))
                    per_rep.append(round(float(v), 2))
        if not vals:
            print(f"{k:>2} {0:>3} {'-':>8} {'-':>8} {'-':>8}  (no samples)")
            continue
        vals.sort()
        print(f"{k:>2} {len(vals):>3} {statistics.median(vals):>8.2f} {vals[0]:>8.2f} {vals[-1]:>8.2f}  {per_rep}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1] if len(sys.argv) > 1 else "results/p2lanes"))

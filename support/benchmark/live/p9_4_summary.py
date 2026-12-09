#!/usr/bin/env python3
"""Summarise the dynamic-table-addition arms: median and range per arm, over repetitions.

Both arms report the same four numbers, so the comparison is one table:
  add_first_row_s, add_synced_s, healthy_stall_s, healthy_rows_during_add
The Flink arm's "add" is a cancel-and-resubmit of the whole pipeline set, which is the point of the test -
it has no in-place addition at all - so `add_synced_s` there also contains the resubmission.
"""
import json
import sys
from pathlib import Path


def med(xs):
    xs = sorted(x for x in xs if x is not None)
    return xs[len(xs) // 2] if xs else None


def rng(xs):
    xs = sorted(x for x in xs if x is not None)
    return (xs[0], xs[-1]) if xs else (None, None)


KEYS = ["hot_bringup_s", "add_first_row_s", "add_synced_s", "healthy_stall_s", "healthy_rows_during_add"]


def main(directory: str) -> int:
    d = Path(directory)
    arms = {}
    for arm in ("pekko", "flink"):
        runs = []
        for f in sorted(d.glob(f"{arm}-rep*.json")):
            try:
                runs.append((f.name, json.load(f.open())))
            except Exception as exc:
                print(f"  WARN: {f} unreadable ({exc})")
        if runs:
            arms[arm] = runs
    if not arms:
        print("no results")
        return 1

    print(f"{'arm':6} {'n':>2} " + " ".join(f"{k:>26}" for k in KEYS))
    for arm, runs in arms.items():
        cells = []
        for k in KEYS:
            vals = [r.get(k) for _, r in runs]
            lo, hi = rng(vals)
            cells.append(f"{med(vals)} [{lo} .. {hi}]".rjust(26))
        print(f"{arm:6} {len(runs):>2} " + " ".join(cells))

    print("\nper-repetition detail")
    for arm, runs in arms.items():
        for name, r in runs:
            print(f"  {name:22} " + " ".join(f"{k}={r.get(k)}" for k in KEYS))
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1] if len(sys.argv) > 1 else "/tmp/flink-bench/results/p9_4"))

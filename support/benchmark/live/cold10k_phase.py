#!/usr/bin/env python3
"""Sample the task catalog's phase histogram while a large batch is being accepted.

`cold10k.sh` gives ten 30-second samples after the accept call returns. That is enough to see "the queue is
not draining", but not enough to answer the question the activator change was made for: *does the queue
drain, and does every table get its turn?* Those need a longer window and a per-sample record.

Why a separate file rather than a flag on `cold10k_watch.py`: `cold10k_watch.py` stops as soon as the catalog
stops growing for two samples, because it measures acceptance. During the DDL phase - which is minutes long -
the catalog is legitimately flat, so it would exit before there was anything to watch. This sampler keeps
going for a fixed wall clock and reports a phase histogram plus the queueing counters instead.

Reads the state instance (`STATE_*`), because since the 2026-12-11 split the catalog, the capture log and the
actor journal live there and the target instance knows nothing about them.

Usage: ./cold10k_phase.py --prefix coldx --seconds 2400 --every 30 \
           --out results/cold10k-20261211/phases.jsonl
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import time


def mysql(sql: str) -> str:
    cmd = ["mysql", "-N", "-B",
           "-h", os.environ["STATE_HOST"], "-P", os.environ["STATE_PORT"],
           "-u", os.environ["STATE_USER"], "-p" + os.environ["STATE_PASS"],
           "-D", os.environ["STATE_DB"], "-e", sql]
    out = subprocess.run(cmd, capture_output=True, text=True)
    if out.returncode != 0:
        # An empty result and "the query failed" are the same string otherwise, and a phase histogram of
        # nothing reads as "all tables finished".
        raise RuntimeError(out.stderr.strip() or "state query failed")
    return (out.stdout or "").strip()


def histogram(prefix: str) -> dict[str, int]:
    like = prefix.replace("_", "\\_") + "\\_%"
    raw = mysql(f"SELECT phase, COUNT(*) FROM pekko_cdc_tasks_v1 "
                f"WHERE table_name LIKE '{like}' GROUP BY phase")
    out: dict[str, int] = {}
    for line in raw.splitlines():
        parts = line.split("\t")
        if len(parts) == 2:
            out[parts[0]] = int(parts[1])
    return out


def api_ms() -> float:
    import urllib.request
    t0 = time.time()
    try:
        with urllib.request.urlopen("http://127.0.0.1:31380/api/v1/cdc-tasks?pageSize=100", timeout=60) as r:
            json.loads(r.read())
    except Exception:
        return -1.0
    return round((time.time() - t0) * 1000, 1)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--prefix", default="coldx")
    ap.add_argument("--seconds", type=int, default=2400)
    ap.add_argument("--every", type=int, default=30)
    ap.add_argument("--out", required=True)
    args = ap.parse_args()

    os.makedirs(os.path.dirname(args.out) or ".", exist_ok=True)
    t0 = time.time()
    with open(args.out, "w") as fh:
        fh.write("")
    while time.time() - t0 < args.seconds:
        t = round(time.time() - t0, 0)
        try:
            hist = histogram(args.prefix)
        except Exception as exc:              # noqa: BLE001 - recorded, not swallowed
            hist = {"error": str(exc)[:200]}
        rec = {"t": t, "phases": hist, "total": sum(hist.values()) if "error" not in hist else -1,
               "api_ms": api_ms()}
        with open(args.out, "a") as fh:
            fh.write(json.dumps(rec) + "\n")
        print(f"t={int(t)}s total={rec['total']} {hist} api={rec['api_ms']}ms", flush=True)
        time.sleep(args.every)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

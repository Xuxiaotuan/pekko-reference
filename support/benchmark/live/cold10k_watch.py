#!/usr/bin/env python3
"""Sample how fast a 10,000-table batch registration is actually accepted.

The batch endpoint is synchronous: `POST /api/v1/cdc-tasks/batch` discovers the source catalog, matches the
regex, and calls `store.submit` once per table inside one Future. At 10,000 tables that Future does not finish
inside Pekko HTTP's 20 s request timeout - the client gets nothing while the server keeps working - so the only
way to measure it is to watch the catalog grow.

Reports rows-per-second and, per sample, the API list latency, because a growing catalog is exactly what makes
that endpoint slow.

Usage: ./cold10k_watch.py --seconds 1800 --out results/cold10k/accept-rate.jsonl
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import time
import urllib.request


def mysql(sql: str) -> str:
    # The task catalog lives in the state domain. Reading it from TGT after the 2026-12-11 split returns nothing,
    # which this script cannot tell apart from "the batch was never accepted".
    cmd = ["mysql", "-N", "-B",
           "-h", os.environ["STATE_HOST"], "-P", os.environ["STATE_PORT"],
           "-u", os.environ["STATE_USER"], "-p" + os.environ["STATE_PASS"],
           "-D", os.environ["STATE_DB"], "-e", sql]
    out = subprocess.run(cmd, capture_output=True, text=True)
    return (out.stdout or "").strip()


def count(prefix: str) -> int:
    like = prefix.replace("_", "\\_") + "%"
    raw = mysql(f"SELECT COUNT(*) FROM pekko_cdc_tasks_v1 WHERE table_name LIKE '{like}'")
    try:
        return int(raw)
    except ValueError:
        return -1


def api_ms() -> float:
    t0 = time.time()
    try:
        with urllib.request.urlopen("http://127.0.0.1:31380/api/v1/cdc-tasks?pageSize=100", timeout=30) as r:
            json.loads(r.read())
    except Exception:
        return -1.0
    return round((time.time() - t0) * 1000, 1)


def heap_mb() -> int:
    total = 0
    names = subprocess.run(
        ["kubectl", "-n", "bigdata-lab", "get", "pods", "-l", "app=pekko-cdc-worker",
         "-o", "jsonpath={range .items[*]}{.metadata.name}{\"\\n\"}{end}"],
        capture_output=True, text=True).stdout.split()
    for pod in names:
        out = subprocess.run(
            ["kubectl", "-n", "bigdata-lab", "exec", pod, "--", "sh", "-c", "awk '/VmRSS/{print $2}' /proc/1/status"],
            capture_output=True, text=True).stdout.strip()
        if out.isdigit():
            total += int(out)
    return total // 1024


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--prefix", default="cold")
    ap.add_argument("--seconds", type=int, default=1800)
    ap.add_argument("--every", type=int, default=30)
    ap.add_argument("--out", required=True)
    args = ap.parse_args()

    os.makedirs(os.path.dirname(args.out) or ".", exist_ok=True)
    t0 = time.time()
    first = count(args.prefix)
    with open(args.out, "w") as fh:
        fh.write(json.dumps({"t": 0.0, "rows": first, "rate_per_s": 0.0,
                             "api_ms": api_ms(), "heap_mb": heap_mb()}) + "\n")
    print(f"t=0 rows={first}", flush=True)

    last_n, last_t = first, 0.0
    while time.time() - t0 < args.seconds:
        time.sleep(args.every)
        t = round(time.time() - t0, 1)
        n = count(args.prefix)
        step = (n - last_n) / max(1e-9, t - last_t)
        rec = {"t": t, "rows": n, "rate_per_s": round(step, 2), "api_ms": api_ms(), "heap_mb": heap_mb()}
        with open(args.out, "a") as fh:
            fh.write(json.dumps(rec) + "\n")
        print(f"t={t}s rows={n} rate={step:.2f}/s api={rec['api_ms']}ms heap={rec['heap_mb']}MiB", flush=True)
        # Stop once the catalog has stopped growing for two consecutive samples: the accept loop has finished
        # (or been abandoned), and continuing to sample only burns wall clock.
        if n == last_n:
            print("catalog stopped growing; stopping", flush=True)
            break
        last_n, last_t = n, t

    total = count(args.prefix)
    elapsed = round(time.time() - t0, 1)
    print(f"=== accepted {total} of 10000 in {elapsed}s "
          f"({(total - first) / max(1e-9, elapsed):.2f}/s while watching)", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

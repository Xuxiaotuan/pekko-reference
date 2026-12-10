#!/usr/bin/env python3
"""Attribute the "writes per business row" budget to actual tables.

Why: `p2_ktput.py` measures instance-level `Innodb_rows_inserted + updated` per business row and gets ~3.05.
That number is a *sum* and says nothing about which table it came from, so it cannot justify any optimisation -
optimising the wrong third is how a "state-store write reduction" becomes a no-op.

This probe counts rows in each candidate table before and after the same burst, so the 3.05 becomes a budget:

    business upsert      target_mirror              expected 1.00 / row
    group ledger         pekko_sync_cdc_group_ledger expected 1.00 / row
    shared log L         pekko_capture_log           expected 1.00 / row
    state journal        event_journal               expected 1/coalesce-batches of rows
    consumer watermark   pekko_capture_consumers_v1  per-table, upserts not inserts

Row counts are exact for inserts (nothing is deleted during a run). `TABLE_ROWS` from
`information_schema` is deliberately NOT used: for InnoDB it is an estimate that can be off by half, which would
make a 5% optimisation invisible.

Usage: ./p2_write_breakdown.py --reps 2 --txns 60 --rows-per-tx 100 --out results/p2writes/breakdown.json
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import time
import urllib.request

API = os.environ.get("CDC_API", "http://127.0.0.1:31380")
DDL = ("(id BIGINT NOT NULL, grp INT NOT NULL, payload VARCHAR(256) NOT NULL, "
       "sent_ms BIGINT NOT NULL, PRIMARY KEY(id)) ENGINE=InnoDB")
SEED_ROWS = 5000

# (label, sql that counts rows). Ordered so the report reads as a cost budget.
# NOTE: `group_ledger` below is a global COUNT(*) delta, and the ledger trims rows older than
# `ledger-retention-minutes` (verified: MIN(committed_at) sits exactly 60 minutes behind NOW()). A delta is
# therefore inserts MINUS deletes and must not be read as an insert count. See
# docs/zh/research/2026-12-10-defect-ledger-count-method.md. The per-table labels are exact.
COUNTERS = [
    ("business_mirror", "SELECT COUNT(*) FROM `{mirror}`"),
    ("group_ledger", "SELECT COUNT(*) FROM pekko_sync_cdc_group_ledger"),
    ("shared_log_capture", "SELECT COUNT(*) FROM pekko_capture_log WHERE capture_id='primary'"),
    ("state_journal", "SELECT COUNT(*) FROM event_journal"),
    ("consumer_watermarks", "SELECT COUNT(*) FROM pekko_capture_consumers_v1 WHERE capture_id='primary'"),
]


def mysql(which: str, sql: str) -> str:
    p = "SRC" if which == "src" else "TGT"
    cmd = ["mysql", "-N", "-B",
           "-h", os.environ[f"{p}_HOST"], "-P", os.environ[f"{p}_PORT"],
           "-u", os.environ[f"{p}_USER"], "-p" + os.environ[f"{p}_PASS"],
           "-D", os.environ[f"{p}_DB"], "-e", sql]
    out = subprocess.run(cmd, capture_output=True, text=True)
    if out.returncode != 0:
        sys.stderr.write(out.stderr)
    return (out.stdout or "").strip()


def num(which: str, sql: str) -> int:
    try:
        return int(mysql(which, sql) or 0)
    except ValueError:
        return -1


def counters(mirror: str) -> dict[str, int]:
    return {label: num("tgt", sql.format(mirror=mirror)) for label, sql in COUNTERS}


def http(path: str, method: str = "GET", body: dict | None = None) -> dict:
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(API + path, data=data, method=method,
                                 headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=60) as resp:
            return json.loads(resp.read() or b"{}")
    except Exception:
        return {}


def all_tasks() -> list[dict]:
    items, after = [], None
    while True:
        doc = http(f"/api/v1/cdc-tasks?pageSize=100" + (f"&after={after}" if after else ""))
        page = doc.get("items") or []
        items += page
        after = doc.get("nextAfter")
        if not after or not page:
            return items


def phase_of(table: str) -> str:
    rows = [t for t in all_tasks() if (t.get("table") or "") == table]
    running = [t for t in rows if t.get("desiredState") == "RUNNING"]
    pool = running or rows
    pool.sort(key=lambda t: t.get("observedAt") or 0, reverse=True)
    return (pool[0].get("phase") or "") if pool else ""


def wait_streaming(table: str, timeout_s: int = 240) -> float | None:
    t0 = time.time()
    while time.time() - t0 < timeout_s:
        if phase_of(table) == "STREAMING":
            return round(time.time() - t0, 2)
        time.sleep(2)
    return None


def _cancel_table(table: str) -> int:
    """Cancel every live task for `table` so the next rep starts from a released admission slot."""
    settled = ("CANCELED", "COMPLETED", "FAILED", "CANCELING")
    cancelled = 0
    for t in all_tasks():
        if (t.get("table") or "") == table and t.get("phase") not in settled:
            tid = t.get("taskId")
            if tid:
                http(f"/api/v1/cdc-tasks/{tid}/cancel", "POST")
                cancelled += 1
    return cancelled

def burst(table: str, txns: int, rows_per_tx: int, id_base: int, timeout_s: int = 300) -> tuple[int, float]:
    """Write `txns` transactions and wait until every row is visible. Returns (rows, seconds)."""
    total = 0
    t0 = time.time()
    for i in range(txns):
        vals = []
        for j in range(rows_per_tx):
            rid = id_base + i * rows_per_tx + j
            vals.append(f"({rid},{rid % 97},'burst-{rid:012d}',{int(time.time() * 1000)})")
        mysql("src", "START TRANSACTION; INSERT INTO `" + table + "` (id,grp,payload,sent_ms) VALUES "
                     + ",".join(vals) + "; COMMIT;")
        total += rows_per_tx
    written = time.time()
    hi = id_base + total
    while time.time() - t0 < timeout_s:
        n = num("tgt", f"SELECT COUNT(*) FROM `{table}_mirror` WHERE id >= {id_base} AND id < {hi}")
        if n >= total:
            break
        time.sleep(0.02)
    return total, max(1e-9, time.time() - t0)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--reps", type=int, default=2)
    ap.add_argument("--txns", type=int, default=60)
    ap.add_argument("--rows-per-tx", type=int, default=100)
    ap.add_argument("--prefix", default="bench_wb")
    ap.add_argument("--out", required=True)
    args = ap.parse_args()

    os.makedirs(os.path.dirname(args.out) or ".", exist_ok=True)
    report = {"reps": [], "txns": args.txns, "rows_per_tx": args.rows_per_tx,
              "started": time.strftime("%Y-%m-%dT%H:%M:%S")}

    for rep in range(1, args.reps + 1):
        table = f"{args.prefix}_r{rep}"
        print(f"########## write-breakdown rep {rep}/{args.reps} ({table}) ##########", flush=True)
        for db, name in (("src", table), ("tgt", f"{table}_mirror")):
            mysql(db, f"DROP TABLE IF EXISTS `{name}`")
            mysql(db, f"CREATE TABLE `{name}` {DDL}")
        mysql("src", f"INSERT INTO `{table}` (id,grp,payload,sent_ms) "
                     f"SELECT n, n%97, CONCAT('seed-',n), 1 FROM ("
                     f"SELECT @r := @r + 1 AS n FROM information_schema.columns a, "
                     f"information_schema.columns b, (SELECT @r := 0) x LIMIT {SEED_ROWS}) y")

        http("/api/v1/cdc-tasks/batch", "POST",
             {"captureId": "primary", "generation": f"wb-{int(time.time())}",
              "tablePattern": f"^{table}$", "targetSuffix": "_mirror"})
        to_stream = wait_streaming(table)
        if to_stream is None:
            print("  FAIL: never reached STREAMING", flush=True)
            report["reps"].append({"rep": rep, "error": "never_streaming"})
            continue
        print(f"  STREAMING after {to_stream}s", flush=True)
        time.sleep(5)

        before = counters(f"{table}_mirror")
        rows, seconds = burst(table, args.txns, args.rows_per_tx, id_base=2_000_000)
        after = counters(f"{table}_mirror")

        delta = {k: after[k] - before[k] for k in before}
        per_row = {k: round(v / max(1, rows), 3) for k, v in delta.items()}
        explained = sum(v for k, v in per_row.items()
                        if k in ("business_mirror", "group_ledger", "shared_log_capture"))
        rec = {"rep": rep, "rows": rows, "seconds": round(seconds, 2),
               "ingress_rows_per_s": round(rows / seconds),
               "to_streaming_s": to_stream,
               "before": before, "after": after,
               "delta": delta, "per_business_row": per_row,
               "explained_per_row": round(explained, 3),
               "unexplained_per_row": round(per_row.get("state_journal", 0)
                                            + per_row.get("consumer_watermarks", 0), 3)}
        report["reps"].append(rec)
        print("  delta " + " ".join(f"{k}={v}" for k, v in delta.items()), flush=True)
        print("  per row " + " ".join(f"{k}={v}" for k, v in per_row.items()), flush=True)
        time.sleep(5)
        # Release this rep's table before the next one starts. `p2_ktput.py` needed exactly this: leaving every
        # rep's table `STREAMING` made the capture side accumulate subscription work, and a later rep could then
        # wait past the worker's whole budget on `capture_not_ready`. Fixed once and not carried over here would
        # be the same propagation mistake this repository has already paid for twice.
        _cancel_table(table)
        time.sleep(2)

    ok = [r for r in report["reps"] if "per_business_row" in r]
    report["n"] = len(ok)
    report["failed_reps"] = [r["rep"] for r in report["reps"] if "error" in r]
    if ok:
        # A median needs an odd count to exist. Taking `vals[len // 2]` reports the larger of two samples as if it
        # were a central tendency, which is how `n=2` produced "median 1355" from `[1264, 1355]`.
        median = {}
        for label, _ in COUNTERS:
            vals = sorted(r["per_business_row"][label] for r in ok)
            median[label] = (vals[len(vals) // 2] if len(vals) >= 3 else None, vals[0], vals[-1])
        report["median_per_row"] = median
    with open(args.out, "w") as fh:
        json.dump(report, fh, indent=2)
    print(f"=== wrote {args.out} (n={report['n']}, failed={report['failed_reps']})", flush=True)
    if ok:
        print("  per business row "
              + " ".join(f"{k}={v[0]} [{v[1]} .. {v[2]}]" for k, v in report["median_per_row"].items()),
              flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

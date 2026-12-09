#!/usr/bin/env python3
"""Measure Pekko's snapshot latency without queue contamination (P10, corrected).

Why this is not just `bench.py pekko --mode snapshot`
----------------------------------------------------
Two measurements in the campaign were lost, for two different reasons that both looked like "timeout":

1. `snapshot-steps = 2` gates every new table, and the admission wait produces **no log line**. A task
   that sits in `QUEUED` for 178 s is indistinguishable from one stuck forever.
2. The task list holds 250+ rows and offers no get-by-id endpoint, so reading a table's phase means
   paging through everything. A poller that reads only page 1 finds nothing and concludes "no progress".

So this script:
  * drains every benchmark task and waits until none is live, so the slots are genuinely free;
  * registers, then times `first_row`, `rows_complete` and `to_streaming` separately;
  * pages through the whole task list when it looks for the phase.

Usage: p10b_measure.py --reps 3 [--rows 128000] [--table bench_clean_snap]
"""
from __future__ import annotations

import argparse
import json
import os
import statistics
import subprocess
import sys
import time
from pathlib import Path

API = os.environ.get("CDC_API", "http://127.0.0.1:31380")


def mysql(db_key: str, sql: str) -> str:
    """Run one statement against the source or target database from the campaign env."""
    prefix = "SRC" if db_key == "src" else "TGT"
    cmd = [
        "mysql", "-N", "-B",
        "-h", os.environ[f"{prefix}_HOST"],
        "-P", os.environ[f"{prefix}_PORT"],
        "-u", os.environ[f"{prefix}_USER"],
        f"-p{os.environ[f'{prefix}_PASS']}",
        "-D", os.environ[f"{prefix}_DB"],
        "-e", sql,
    ]
    out = subprocess.run(cmd, capture_output=True, text=True)
    return (out.stdout or "").strip()


def curl(args: list[str]) -> str:
    return subprocess.run(["curl", "-s", "-m", "25", *args],
                          capture_output=True, text=True).stdout


def all_tasks() -> list[dict]:
    """Every task, paged. Reading only page 1 is what broke the first version."""
    items, after = [], None
    while True:
        url = f"{API}/api/v1/cdc-tasks?pageSize=100" + (f"&after={after}" if after else "")
        try:
            doc = json.loads(curl([url]))
        except Exception:
            break
        page = doc.get("items") or []
        items += page
        after = doc.get("nextAfter")
        if not after or not page:
            break
    return items


def live_bench_tasks() -> list[dict]:
    return [t for t in all_tasks()
            if (t.get("table") or "").startswith("bench_")
            and t.get("phase") not in ("CANCELED", "COMPLETED", "FAILED")]


def drain(timeout_s: int = 150) -> bool:
    for t in live_bench_tasks():
        tid = t.get("taskId")
        if tid:
            curl(["-X", "POST", f"{API}/api/v1/cdc-tasks/{tid}/cancel"])
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        if not live_bench_tasks():
            return True
        time.sleep(2)
    return False


def phase_of(table: str) -> str:
    rows = [t for t in all_tasks() if (t.get("table") or "") == table]
    if not rows:
        return ""
    rows.sort(key=lambda t: t.get("observedAt") or 0, reverse=True)
    return rows[0].get("phase", "")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--reps", type=int, default=3)
    ap.add_argument("--rows", type=int, default=128000)
    ap.add_argument("--table", default="bench_clean_snap")
    ap.add_argument("--out", default="results/p10b")
    args = ap.parse_args()

    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    lock = out / ".lock"
    if lock.exists():
        print(f"FAIL: {lock} exists (remove it if a run died)", file=sys.stderr)
        return 1
    lock.mkdir()
    try:
        (out / "conditions.txt").write_text(
            f"reps: {args.reps}\nrows: {args.rows}\ntable: {args.table}\n"
            f"started: {time.strftime('%Y-%m-%dT%H:%M:%S')}\n"
        )
        samples = []
        for rep in range(1, args.reps + 1):
            print(f"########## rep {rep}/{args.reps} ##########", flush=True)
            if not drain():
                print("  WARN: could not drain live tasks; slots may not be free")

            table = f"{args.table}_r{rep}"
            mysql("src", f"DROP TABLE IF EXISTS `{table}`")
            mysql("tgt", f"DROP TABLE IF EXISTS `{table}_mirror`")
            ddl = ("(id BIGINT NOT NULL, grp INT NOT NULL, payload VARCHAR(256) NOT NULL, "
                   "sent_ms BIGINT NOT NULL, PRIMARY KEY(id)) ENGINE=InnoDB")
            mysql("src", f"CREATE TABLE `{table}` {ddl}")
            mysql("tgt", f"CREATE TABLE `{table}_mirror` {ddl}")
            # Row generator: a fixed hand-written UNION chain caps out (6 digits of 10/10/10/10/3/2 =
            # 60,000 rows, which silently padded a 128,000-row table with 58,000 and made every
            # repetition wait out its timeout). information_schema.columns is a large enough cross join.
            mysql("src",
                  f"INSERT INTO `{table}` (id,grp,payload,sent_ms) "
                  f"SELECT n, n%16, CONCAT('c-',n), UNIX_TIMESTAMP()*1000 FROM ("
                  f"SELECT @row := @row + 1 AS n FROM information_schema.columns a, "
                  f"information_schema.columns b, (SELECT @row := 0) r LIMIT {args.rows}) x")
            seeded = mysql("src", f"SELECT COUNT(*) FROM `{table}`")
            print(f"  seeded {seeded} rows", flush=True)

            gen = f"p10b-{int(time.time())}-{rep}"
            t0 = time.time()
            resp = curl(["-X", "POST", f"{API}/api/v1/cdc-tasks/batch",
                         "-H", "Content-Type: application/json",
                         "-d", json.dumps({"captureId": "primary", "generation": gen,
                                           "tablePattern": f"^{table}$",
                                           "targetSuffix": "_mirror"})])
            try:
                created = json.loads(resp).get("created")
            except Exception:
                created = None
            print(f"  registered (created={created})", flush=True)

            first_row = rows_done = to_stream = None
            deadline = t0 + 600
            while time.time() < deadline:
                cnt = int(mysql("tgt", f"SELECT COUNT(*) FROM `{table}_mirror`") or 0)
                el = time.time() - t0
                if first_row is None and cnt > 0:
                    first_row = round(el, 3)
                if cnt >= args.rows:
                    rows_done = round(el, 3)
                    break
                time.sleep(0.1)

            while time.time() < deadline:
                ph = phase_of(table)
                if ph == "STREAMING":
                    to_stream = round(time.time() - t0, 3)
                    break
                time.sleep(0.2)

            sample = {"rep": rep, "table": table, "rows": args.rows, "created": created,
                      "first_row_s": first_row, "rows_complete_s": rows_done,
                      "to_streaming_s": to_stream}
            print(f"  rep {rep}: {sample}", flush=True)
            samples.append(sample)
            (out / f"pekko-snap-rep{rep}.json").write_text(json.dumps(sample, indent=2))
            drain()

        ok = [s for s in samples if s["to_streaming_s"]]
        print("\n=== summary ===")
        print(f"completed {len(ok)}/{len(samples)}")
        for key in ("first_row_s", "rows_complete_s", "to_streaming_s"):
            vals = [s[key] for s in ok if s.get(key)]
            if vals:
                print(f"  {key}: median {statistics.median(vals):.3f}s "
                      f"[{min(vals):.3f} .. {max(vals):.3f}] n={len(vals)}")
        (out / "samples.json").write_text(json.dumps(samples, indent=2))
        return 0
    finally:
        try:
            lock.rmdir()
        except OSError:
            pass


if __name__ == "__main__":
    raise SystemExit(main())

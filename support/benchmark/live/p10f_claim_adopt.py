#!/usr/bin/env python3
"""Prove (or disprove) that a cancelled initialisation does not wedge its target table.

The defect
----------
`pekko_bootstrap_targets` is claimed *before* the first snapshot page lands, and the cluster cancel path
(kernel `stepAsync`) never reaches `BootstrapRunner.cancelStep`, so a cancelled task leaves its owner row
behind. The P10 benchmark only kept running because every repetition used a unique table name
(`bench_clean_snap_r1`, `_r2`, ...): re-using a name failed with `target_owner_conflict`
("target already belongs to another initialization") even after the target table had been dropped and
re-created, i.e. even when nothing was left to protect.

The rule the product needs
-------------------------
A claim over an *empty* target is not property. The next initialisation may take it over; a claim over a
populated target stays, because taking that over must remain an explicit `replacesTaskId` decision.

What this script does
---------------------
1. create + seed `bench_adopt` (same name every time, no `_rN` suffix),
2. bootstrap it to STREAMING,
3. cancel the task and wait until no benchmark task is live,
4. DROP and re-create the target table, so the target is empty while the owner row survives,
5. submit the same table name again and wait for STREAMING.

Usage: p10f_claim_adopt.py [--rows 20000] [--table bench_adopt]
Exit code 0 = the second bootstrap reached STREAMING; 1 = it did not (with the observed phase/error).
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import time
from pathlib import Path

API = os.environ.get("CDC_API", "http://127.0.0.1:31380")
DDL = ("(id BIGINT NOT NULL, grp INT NOT NULL, payload VARCHAR(256) NOT NULL, "
       "sent_ms BIGINT NOT NULL, PRIMARY KEY(id)) ENGINE=InnoDB")


def mysql(db_key: str, sql: str) -> str:
    prefix = "SRC" if db_key == "src" else "TGT"
    cmd = ["mysql", "-N", "-B",
           "-h", os.environ[f"{prefix}_HOST"],
           "-P", os.environ[f"{prefix}_PORT"],
           "-u", os.environ[f"{prefix}_USER"],
           f"-p{os.environ[f'{prefix}_PASS']}",
           "-D", os.environ[f"{prefix}_DB"],
           "-e", sql]
    out = subprocess.run(cmd, capture_output=True, text=True)
    if out.returncode != 0:
        print(f"  mysql({db_key}) failed: {(out.stderr or '').strip()[:200]}", flush=True)
    return (out.stdout or "").strip()


def curl(args: list[str]) -> str:
    return subprocess.run(["curl", "-s", "-m", "25", *args],
                          capture_output=True, text=True).stdout


def all_tasks() -> list[dict]:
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


def bench_tasks(table: str) -> list[dict]:
    return [t for t in all_tasks() if (t.get("table") or "") == table]


def phase_of(table: str) -> str:
    rows = bench_tasks(table)
    running = [t for t in rows if t.get("desiredState") == "RUNNING"]
    pool = running or rows
    pool.sort(key=lambda t: t.get("observedAt") or 0, reverse=True)
    return (pool[0].get("phase") or "") if pool else ""


def task_id_of(table: str) -> str:
    rows = bench_tasks(table)
    rows.sort(key=lambda t: t.get("observedAt") or 0, reverse=True)
    return (rows[0].get("taskId") or "") if rows else ""


def drain(timeout_s: int = 120) -> bool:
    live = [t for t in all_tasks()
            if (t.get("table") or "").startswith("bench_")
            and t.get("phase") not in ("CANCELED", "COMPLETED", "FAILED")]
    for t in live:
        tid = t.get("taskId")
        if tid:
            curl(["-X", "POST", f"{API}/api/v1/cdc-tasks/{tid}/cancel"])
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        if not [t for t in all_tasks()
                if (t.get("table") or "").startswith("bench_")
                and t.get("phase") not in ("CANCELED", "COMPLETED", "FAILED")]:
            return True
        time.sleep(2)
    return False


def make_tables(table: str, rows: int) -> None:
    for db, name in (("src", table), ("tgt", f"{table}_mirror")):
        mysql(db, f"DROP TABLE IF EXISTS `{name}`")
        mysql(db, f"CREATE TABLE `{name}` {DDL}")
    mysql("src",
          f"INSERT INTO `{table}` (id,grp,payload,sent_ms) "
          f"SELECT n, n%16, CONCAT('c-',n), UNIX_TIMESTAMP()*1000 FROM ("
          f"SELECT @row := @row + 1 AS n FROM information_schema.columns a, "
          f"information_schema.columns b, (SELECT @row := 0) r LIMIT {rows}) x")


def submit(table: str, tag: str) -> None:
    gen = f"p10f-{tag}-{int(time.time())}"
    resp = curl(["-X", "POST", f"{API}/api/v1/cdc-tasks/batch",
                 "-H", "Content-Type: application/json",
                 "-d", json.dumps({"captureId": "primary", "generation": gen,
                                   "tablePattern": f"^{table}$",
                                   "targetSuffix": "_mirror"})])
    print(f"  submitted generation={gen} resp={resp[:160]}", flush=True)


def wait_streaming(table: str, timeout_s: int) -> tuple[bool, str, str]:
    deadline = time.time() + timeout_s
    last = ""
    while time.time() < deadline:
        ph = phase_of(table)
        if ph and ph != last:
            print(f"  phase={ph}", flush=True)
            last = ph
        if ph == "STREAMING":
            return True, ph, ""
        if ph in ("FAILED", "PAUSED"):
            rows = [t for t in bench_tasks(table) if (t.get("phase") or "") == ph]
            detail = ""
            if rows:
                detail = json.dumps(rows[-1])[:400]
            return False, ph, detail
        time.sleep(1)
    return False, last or "(none)", "timeout"


def owner_rows(table: str) -> list[str]:
    out = mysql("tgt", "SELECT bootstrap_id FROM pekko_bootstrap_targets "
                       f"WHERE table_name='{table}_mirror'")
    return [line for line in out.splitlines() if line]


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--rows", type=int, default=20000)
    ap.add_argument("--table", default="bench_adopt")
    ap.add_argument("--timeout", type=int, default=240)
    ap.add_argument("--out", default="results/p10f")
    args = ap.parse_args()

    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    report: dict = {"table": args.table, "rows": args.rows,
                    "started": time.strftime("%Y-%m-%dT%H:%M:%S")}

    print("=== step 0: drain every live benchmark task ===", flush=True)
    drained = drain()
    print(f"  drained={drained}", flush=True)

    print("=== step 1: fresh source + target, seeded ===", flush=True)
    make_tables(args.table, args.rows)
    print(f"  source rows={mysql('src', f'SELECT COUNT(*) FROM `{args.table}`')}", flush=True)

    print("=== step 2: first bootstrap must reach STREAMING ===", flush=True)
    submit(args.table, "first")
    ok1, ph1, detail1 = wait_streaming(args.table, args.timeout)
    first_id = task_id_of(args.table)
    report.update({"first_ok": ok1, "first_phase": ph1, "first_task": first_id})
    print(f"  first ok={ok1} phase={ph1} task={first_id}", flush=True)
    if not ok1:
        report["failure"] = f"first bootstrap did not stream: {ph1} {detail1}"
        (out / "p10f.json").write_text(json.dumps(report, indent=2))
        print("FAIL: the baseline bootstrap never reached STREAMING; test is meaningless", flush=True)
        return 1

    print("=== step 3: cancel it and wait until nothing is live ===", flush=True)
    drain()
    time.sleep(3)
    owners = owner_rows(args.table)
    report["owners_after_cancel"] = owners
    print(f"  ownership rows for {args.table}_mirror: {owners}", flush=True)

    print("=== step 4: wipe the target, keep the table name ===", flush=True)
    mysql("tgt", f"DROP TABLE IF EXISTS `{args.table}_mirror`")
    mysql("tgt", f"CREATE TABLE `{args.table}_mirror` {DDL}")
    print(f"  target rows={mysql('tgt', f'SELECT COUNT(*) FROM `{args.table}_mirror`')}", flush=True)

    print("=== step 5: second bootstrap on the same name must reach STREAMING ===", flush=True)
    submit(args.table, "second")
    ok2, ph2, detail2 = wait_streaming(args.table, args.timeout)
    second_id = task_id_of(args.table)
    report.update({"second_ok": ok2, "second_phase": ph2, "second_task": second_id,
                   "second_detail": detail2, "owners_after_retry": owner_rows(args.table)})
    print(f"  second ok={ok2} phase={ph2} task={second_id}", flush=True)
    if not ok2:
        print(f"  detail={detail2}", flush=True)
    print("  owners now:", owner_rows(args.table), flush=True)
    drain()

    report["verdict"] = "PASS" if ok2 else "FAIL"
    (out / "p10f.json").write_text(json.dumps(report, indent=2))
    print(f"\n=== {report['verdict']}: table '{args.table}' "
          f"{'could' if ok2 else 'could NOT'} be re-initialised after a cancel ===", flush=True)
    return 0 if ok2 else 1


if __name__ == "__main__":
    raise SystemExit(main())

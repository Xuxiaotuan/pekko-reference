#!/usr/bin/env python3
"""Does `sub-span-parallelism = K` actually overlap K lanes on the live path, and what does it cost?

The paper's P3 claim is that a single `TableActor` fans one batch across `K` primary-key lanes with an
async FIFO per lane, so a slow lane cannot head-of-line-block its siblings. That claim has unit tests but
never a speedup curve, and two earlier guesses about where the time goes (the ledger's de-duplication
`SELECT`, and "each of the 4 segments pays the ledger four times") were both later retracted. So this
script measures the curve directly instead of arguing about it.

Per repetition it reports:
  * `ingest_rows_per_sec` - rows committed to the source / seconds to write them
  * `e2e_rows_per_sec`    - rows / seconds until every row is visible in the target
  * `p50/p95/p99_ms`      - per-transaction visibility latency
  * `ledger_rows_per_row` - group-ledger rows inserted per business row (structural, not sampled)
  * `state_write_rows`    - `Innodb_rows_inserted + updated` on the **state** instance per business row

Why the state instance is read separately: the deployment was split so `L/J/D` (capture log, actor journal,
source anchors) live on their own MySQL with their own buffer pool, and the business mirrors plus the group
ledger live on the target instance. Reading counters from the target and calling them "state writes" was true
only before the split; after it, that number would describe the mirrors and be silently mislabelled. `TGT_*`
is the target instance; `STATE_*` is the state instance; both are read, and neither is inferred from the other.

Usage: ./p2_ktput.py --lane 4 --reps 5 --rows-per-tx 100 --txns 100 --out results/p2/k4.json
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
LEDGER = "pekko_sync_cdc_group_ledger"
# Tables that live on the state instance (capture offsets/history and the control tables).
STATE_TABLES = ["capture_offsets", "capture_history", "pekko_cdc_tasks_v1"]
# Tables that live on the target instance (the group ledger moved there with the mirrors).
TARGET_TABLES = [LEDGER]


def mysql(which: str, sql: str) -> str:
    p = {"src": "SRC", "tgt": "TGT", "state": "STATE"}[which]
    cmd = ["mysql", "-N", "-B", "-h", os.environ[f"{p}_HOST"], "-P", os.environ[f"{p}_PORT"],
           "-u", os.environ[f"{p}_USER"], f"-p{os.environ[f'{p}_PASS']}",
           "-D", os.environ[f"{p}_DB"], "-e", sql]
    out = subprocess.run(cmd, capture_output=True, text=True)
    return (out.stdout or "").strip()


def status_counters() -> dict[str, int]:
    """Instance-wide row counters of the **state** instance, so write amplification is measured, not inferred.

    Deliberately not the target: since the domain split these counters describe `L/J/D` only, and reading them
    from the target instance would report the mirrors' writes under the state-write column.
    """
    raw = mysql("state", "SHOW GLOBAL STATUS WHERE Variable_name IN "
                       "('Innodb_rows_inserted','Innodb_rows_updated','Innodb_rows_deleted',"
                       "'Com_insert','Com_update','Com_select')")
    out = {}
    for line in raw.splitlines():
        parts = line.split("\t")
        if len(parts) == 2:
            try:
                out[parts[0]] = int(parts[1])
            except ValueError:
                pass
    return out


def table_sizes() -> dict[str, int]:
    """Bytes held by the ledger (target) and by the control tables (state), read from each instance."""
    out: dict[str, int] = {}
    for which, db_key, names in (("tgt", "TGT_DB", TARGET_TABLES), ("state", "STATE_DB", STATE_TABLES)):
        listed = ",".join(f"'{t}'" for t in names)
        raw = mysql(which, f"SELECT table_name, IFNULL(data_length,0)+IFNULL(index_length,0) "
                           f"FROM information_schema.tables "
                           f"WHERE table_schema='{os.environ[db_key]}' AND table_name IN ({listed})")
        for line in raw.splitlines():
            parts = line.split("\t")
            if len(parts) == 2:
                out[parts[0]] = int(parts[1])
    return out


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
            break
    return items


def phase_of(table: str) -> str:
    rows = [t for t in all_tasks() if (t.get("table") or "") == table]
    running = [t for t in rows if t.get("desiredState") == "RUNNING"]
    pool = running or rows
    pool.sort(key=lambda t: t.get("observedAt") or 0, reverse=True)
    return (pool[0].get("phase") or "") if pool else ""


def cancel_tables(tables: list[str], timeout_s: int = 120) -> int:
    """Cancel every live task for these tables and wait until none is live.

    `p9_4_dynamic_add.py` needed exactly this and `p2_ktput.py` did not have it, which cost a whole sweep:
    a cancelled task leaves its capture subscription row behind, so re-using a table name makes the new task
    collide with a row whose status is already `CAPTURE_STOPPED`, and the table then sits in `QUEUED` with no
    bootstrap and no failure code at all. Three arms x three repetitions all failed that way and the arm reports
    read `never reached STREAMING` - indistinguishable from a product defect.

    `CANCELING` counts as settled: a task only leaves that phase when the worker entity that owns it writes the
    terminal state, so if that entity is gone the row stays there forever and no longer holds an admission slot.
    """
    settled = ("CANCELED", "COMPLETED", "FAILED", "CANCELING")
    wanted = set(tables)
    cancelled = 0
    for t in all_tasks():
        if (t.get("table") or "") in wanted and t.get("phase") not in settled:
            tid = t.get("taskId")
            if tid:
                http(f"/api/v1/cdc-tasks/{tid}/cancel", "POST")
                cancelled += 1
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        live = [t for t in all_tasks()
                if (t.get("table") or "") in wanted and t.get("phase") not in settled]
        if not live:
            break
        time.sleep(2)
    return cancelled


def wait_streaming(table: str, timeout_s: int = 240) -> float | None:
    t0 = time.time()
    while time.time() - t0 < timeout_s:
        if phase_of(table) == "STREAMING":
            return round(time.time() - t0, 2)
        time.sleep(2)
    return None


def seed(table: str, rows: int) -> None:
    mysql("src", f"DELETE FROM `{table}`")
    mysql("src", f"INSERT INTO `{table}` (id,grp,payload,sent_ms) "
                 f"SELECT n, n%97, CONCAT('seed-',n), 1 FROM ("
                 f"SELECT @r := @r + 1 AS n FROM information_schema.columns a, "
                 f"information_schema.columns b, (SELECT @r := 0) x LIMIT {rows}) y")


def burst(table: str, txns: int, rows_per_tx: int, id_base: int, timeout_s: int = 300) -> dict:
    """Writes `txns` transactions back to back and follows the target until it catches up."""
    commits, total = [], 0
    t_start = time.time()
    for i in range(txns):
        vals = []
        for j in range(rows_per_tx):
            rid = id_base + i * rows_per_tx + j
            vals.append(f"({rid},{rid % 97},'burst-{rid:012d}',{int(time.time() * 1000)})")
        mysql("src", "START TRANSACTION; INSERT INTO `" + table + "` (id,grp,payload,sent_ms) VALUES "
                     + ",".join(vals) + "; COMMIT;")
        total += rows_per_tx
        commits.append((time.time(), total))
    t_written = time.time()

    hi = id_base + total
    samples = []
    t0 = time.time()
    while time.time() - t0 < timeout_s:
        cnt = int(mysql("tgt", f"SELECT COUNT(*) FROM `{table}_mirror` WHERE id >= {id_base} AND id < {hi}") or 0)
        samples.append((time.time(), cnt))
        if cnt >= total:
            break
        time.sleep(0.02)
    t_done = samples[-1][0] if samples else time.time()

    lat = []
    for commit_t, expected in commits:
        seen = next((t for t, c in samples if c >= expected), None)
        if seen is not None:
            lat.append(max(0.0, (seen - commit_t) * 1000.0))
    lat.sort()

    def pct(p: float):
        if not lat:
            return None
        k = min(len(lat) - 1, max(0, int(round(p / 100.0 * len(lat))) - 1))
        return round(lat[k], 1)

    return {
        "rows": total,
        "write_seconds": round(t_written - t_start, 3),
        "ingest_rows_per_sec": round(total / max(1e-6, t_written - t_start)),
        "converge_seconds": round(t_done - t_start, 3),
        "e2e_rows_per_sec": round(total / max(1e-6, t_done - t_start)),
        "p50_ms": pct(50), "p95_ms": pct(95), "p99_ms": pct(99),
        "max_ms": round(lat[-1], 1) if lat else None,
        "lagging_rows": total - (samples[-1][1] if samples else 0),
    }


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--lane", type=int, required=True, help="the K the deployment is currently running")
    ap.add_argument("--reps", type=int, default=5)
    ap.add_argument("--txns", type=int, default=100)
    ap.add_argument("--rows-per-tx", type=int, default=100)
    ap.add_argument("--out", required=True)
    ap.add_argument(
        "--require-reps",
        type=int,
        default=-1,
        help="valid samples required for a successful exit (default: equal to --reps; 0 disables)")
    args = ap.parse_args()

    os.makedirs(os.path.dirname(args.out) or ".", exist_ok=True)
    run_tag = time.strftime("%H%M%S")
    report = {"lane": args.lane, "reps": args.reps, "rows_per_tx": args.rows_per_tx, "run_tag": run_tag,
              "txns": args.txns, "samples": [], "started": time.strftime("%Y-%m-%dT%H:%M:%S")}
    for rep in range(1, args.reps + 1):
        # `run_tag` distinguishes two runs of the same arm. Without it, repeating an arm re-uses table names whose
        # capture subscription rows are still present (cancelled tasks keep theirs), and the new task collides
        # with a `CAPTURE_STOPPED` row: it lands in `QUEUED` and is never bootstrapped.
        table = f"bench_k{args.lane}_{run_tag}_r{rep}"
        print(f"########## K={args.lane} rep {rep}/{args.reps} ({table}) ##########", flush=True)
        stale = cancel_tables([f"bench_k{args.lane}_{run_tag}_r{rep}", table])
        if stale:
            print(f"  cancelled {stale} stale task(s) for this name", flush=True)
        for db, name in (("src", table), ("tgt", f"{table}_mirror")):
            mysql(db, f"DROP TABLE IF EXISTS `{name}`")
            mysql(db, f"CREATE TABLE `{name}` {DDL}")
        seed(table, SEED_ROWS)

        http("/api/v1/cdc-tasks/batch", "POST",
             {"captureId": "primary", "generation": f"p2-k{args.lane}-{int(time.time())}",
              "tablePattern": f"^{table}$", "targetSuffix": "_mirror"})
        to_stream = wait_streaming(table)
        if to_stream is None:
            print("  FAIL: never reached STREAMING", flush=True)
            report["samples"].append({"rep": rep, "error": "never_streaming"})
            continue
        print(f"  STREAMING after {to_stream}s", flush=True)
        time.sleep(5)

        before_c, before_s = status_counters(), table_sizes()
        ledger_before = int(mysql("tgt", f"SELECT COUNT(*) FROM {LEDGER}") or 0)
        res = burst(table, args.txns, args.rows_per_tx, id_base=1_000_000)
        after_c, after_s = status_counters(), table_sizes()
        ledger_after = int(mysql("tgt", f"SELECT COUNT(*) FROM {LEDGER}") or 0)

        res["rep"] = rep
        res["table"] = table
        res["to_streaming_s"] = to_stream
        res["ledger_rows_added"] = ledger_after - ledger_before
        res["ledger_rows_per_row"] = round((ledger_after - ledger_before) / max(1, res["rows"]), 4)
        res["ledger_bytes_added"] = after_s.get(LEDGER, 0) - before_s.get(LEDGER, 0)
        res["state_write_rows"] = (after_c.get("Innodb_rows_inserted", 0) - before_c.get("Innodb_rows_inserted", 0)
                                   + after_c.get("Innodb_rows_updated", 0) - before_c.get("Innodb_rows_updated", 0))
        res["counter_delta"] = {k: after_c.get(k, 0) - before_c.get(k, 0) for k in after_c}

        # A negative delta on a cumulative server counter cannot happen inside one rep. It means the instance
        # restarted between the two reads, so `before` and `after` belong to different servers - and every number
        # derived from them (throughput, state writes per row) describes a restart, not this arm. Observed on
        # 2026-10-12: `k1a1` rep 1 reported `state writes -3500064` and `e2e 123 rows/s` at `p99 45,757 ms`,
        # with `Uptime = 567 s` after a ten-minute sweep. Rejected rather than averaged: a data point that
        # cannot be true must not enter a median.
        premature = {k: v for k, v in res["counter_delta"].items()
                     if k in ("Innodb_rows_inserted", "Innodb_rows_updated", "Com_insert", "Com_update")
                     and v < 0}
        if premature:
            res["error"] = "instance_restarted_mid_run"
            res["invalid_counters"] = premature
            report["samples"].append(res)
            print(f"  REJECTED rep {rep}: cumulative counters went backwards {premature} "
                  f"- the target instance restarted during this rep", flush=True)
            cancel_tables([table])
            time.sleep(2)
            continue

        res["state_write_rows_per_row"] = round(res["state_write_rows"] / max(1, res["rows"]), 4)

        # The user-facing acceptance criterion: the target must hold exactly what was written. A throughput number
        # from a rep whose content is wrong is worse than no number - it looks like evidence. Seed rows plus this
        # burst is the whole expectation, because the mirror was created empty for this rep.
        mirror_total = int(mysql("tgt", f"SELECT COUNT(*) FROM `{table}_mirror`") or 0)
        expected_total = SEED_ROWS + res["rows"]
        if mirror_total != expected_total:
            res["error"] = "content_mismatch"
            res["mirror_rows"], res["expected_rows"] = mirror_total, expected_total
            report["samples"].append(res)
            print(f"  REJECTED rep {rep}: target holds {mirror_total} rows, expected {expected_total}", flush=True)
            cancel_tables([table])
            time.sleep(2)
            continue

        report["samples"].append(res)
        print(f"  e2e {res['e2e_rows_per_sec']} rows/s, p99 {res['p99_ms']} ms, "
              f"ledger +{res['ledger_rows_added']} rows / {res['ledger_bytes_added']} B, "
              f"state writes {res['state_write_rows']}", flush=True)
        time.sleep(5)
        # Release this rep's table before the next one starts.
        #
        # Without this every rep left its table `STREAMING`, so capture accumulated work: by the sixth rep the
        # capture side was materialising subscriptions for six live tables on two pods, and a brand-new table
        # could stay `capture_not_ready` past the runner's whole wait budget (~42 s at 8 backoffs) and be parked
        # in `PAUSED`. That is a property of the harness, not of `K`, and it made reps incomparable: the same
        # arm was measured under a steadily rising baseline. Two of nine reps failed that way on 2026-12-10.
        cancel_tables([table])
        time.sleep(2)

    ok = [s for s in report["samples"] if "e2e_rows_per_sec" in s]
    if ok:
        vals = sorted(s["e2e_rows_per_sec"] for s in ok)
        report["e2e_min"], report["e2e_max"] = vals[0], vals[-1]
        report["n"] = len(vals)
        report["e2e_samples"] = vals
        # A median needs an odd count to exist at all. The previous version took `vals[len // 2]`, i.e. the
        # upper middle, so `n = 2` reported `1355` for the pair `[1264, 1355]` - a number that appears to be a
        # central tendency and is simply the larger sample. With `n < 3` the median is left undefined and the
        # caller must read the samples and their range instead.
        report["e2e_median"] = vals[len(vals) // 2] if len(vals) >= 3 else None
        lr = sorted(s["ledger_rows_per_row"] for s in ok)
        report["ledger_rows_per_row_median"] = lr[len(lr) // 2]
        sw = sorted(s["state_write_rows_per_row"] for s in ok)
        report["state_write_rows_per_row_median"] = sw[len(sw) // 2]
        report["failed_reps"] = [s["rep"] for s in report["samples"] if "error" in s]
    with open(args.out, "w") as fh:
        json.dump(report, fh, indent=2)
    if report.get("e2e_median") is None and ok:
        print(f"=== K={args.lane} n={len(ok)} samples {vals} rows/s "
              f"(median undefined below n=3), wrote {args.out}", flush=True)
    else:
        print(f"=== K={args.lane} e2e median {report.get('e2e_median')} rows/s "
              f"[{report.get('e2e_min')} .. {report.get('e2e_max')}], wrote {args.out}", flush=True)

    # "Fewer samples than expected" must not look like success.
    #
    # This script used to return 0 whatever happened, and the outer sweep only printed the exit code, so a run that
    # produced two usable samples out of three was indistinguishable from a complete one - which is how a two-sample
    # median reached a results table. The caller needs a non-zero status to refuse the numbers, and the numbers
    # themselves are not deleted: they stay in the JSON with `failed_reps` naming the gaps.
    required = args.reps if args.require_reps < 0 else args.require_reps
    if required > 0 and len(ok) < required:
        print(f"INCOMPLETE: {len(ok)} valid sample(s), {required} required "
              f"(failed reps: {report.get('failed_reps')})", flush=True)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

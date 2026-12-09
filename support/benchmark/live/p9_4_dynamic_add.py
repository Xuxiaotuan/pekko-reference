#!/usr/bin/env python3
"""Dynamic table addition, both arms, same footprint.

The question
------------
The paper claims Pekko can add a table to a running deployment without disturbing the tables that are
already streaming. Flink's SQL model has no equivalent: a pipeline set is fixed at submission, so adding one
means cancelling and resubmitting the job.

What makes this measurable rather than rhetorical
-------------------------------------------------
Both arms run five hot tables receiving one row per second each, with a sampler reading the *sum* of their
five target mirrors every two seconds. A table that stops landing rows shows up as a flat sum, so
"did the other five keep writing while the sixth table was added?" becomes a number: the longest run of
consecutive samples with no growth.

Reported per arm:
  * `add_first_row_s` — request to first row of the new table's mirror
  * `add_synced_s` — request to the new table reaching STREAMING (Pekko) / fully synced (Flink)
  * `healthy_stall_s` — longest interval in which the five existing mirrors did not grow at all
  * `healthy_rows_during_add` — rows the five existing tables added between request and the window end

Usage (on the cluster node, with env.sh sourced):
  ./p9_4_dynamic_add.py --arm pekko --out results/p9_4/pekko.json
  ./p9_4_dynamic_add.py --arm flink --out results/p9_4/flink.json
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import threading
import time

API = os.environ.get("CDC_API", "http://127.0.0.1:31380")
NS = "bigdata-lab"
JM = "deploy/flink-bench-jm"
# Per-repetition table names. Reusing one set of names across repetitions does not work: cancelling a task
# leaves its capture subscription row behind, and a re-registration of the same table then collides with it -
# observed as `TABLE_ALREADY_SUBSCRIBED` plus `target claim ...` on the fourth registration of `dyn_h4`, which
# made the whole repetition unmeasurable. `p10b_measure.py` uses `_rN` names for the same reason.
_BASE_HOT = ["dyn_h1", "dyn_h2", "dyn_h3", "dyn_h4", "dyn_h5"]
_BASE_NEW = "dyn_n1"
HOT: list[str] = list(_BASE_HOT)
NEW = _BASE_NEW
NEW_ROWS = 20_000
DDL = ("(id BIGINT NOT NULL, grp INT NOT NULL, payload VARCHAR(256) NOT NULL, "
       "sent_ms BIGINT NOT NULL, PRIMARY KEY(id)) ENGINE=InnoDB")


def mysql(which: str, sql: str) -> str:
    p = "SRC" if which == "src" else "TGT"
    cmd = ["mysql", "-N", "-B", "-h", os.environ[f"{p}_HOST"], "-P", os.environ[f"{p}_PORT"],
           "-u", os.environ[f"{p}_USER"], f"-p{os.environ[f'{p}_PASS']}",
           "-D", os.environ[f"{p}_DB"], "-e", sql]
    out = subprocess.run(cmd, capture_output=True, text=True)
    return (out.stdout or "").strip()


def curl(args: list[str]) -> str:
    return subprocess.run(["curl", "-s", "-m", "25", *args], capture_output=True, text=True).stdout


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


def phase_of(table: str) -> str:
    rows = [t for t in all_tasks() if (t.get("table") or "") == table]
    running = [t for t in rows if t.get("desiredState") == "RUNNING"]
    pool = running or rows
    pool.sort(key=lambda t: t.get("observedAt") or 0, reverse=True)
    return (pool[0].get("phase") or "") if pool else ""


def make_pair(table: str, rows: int) -> None:
    for db, name in (("src", table), ("tgt", f"{table}_mirror")):
        mysql(db, f"DROP TABLE IF EXISTS `{name}`")
        mysql(db, f"CREATE TABLE `{name}` {DDL}")
    if rows:
        mysql("src",
              f"INSERT INTO `{table}` (id,grp,payload,sent_ms) SELECT n, n%16, CONCAT('c-',n), 1 FROM ("
              f"SELECT @row := @row + 1 AS n FROM information_schema.columns a, "
              f"information_schema.columns b, (SELECT @row := 0) r LIMIT {rows}) x")


def healthy_sum() -> int:
    subs = "+".join(f"(SELECT COUNT(*) FROM `{t}_mirror`)" for t in HOT)
    out = mysql("tgt", f"SELECT {subs} AS s")
    return int(out or 0)


class Sampler(threading.Thread):
    """Samples the sum of the five hot mirrors every two seconds."""

    def __init__(self) -> None:
        super().__init__(daemon=True)
        self.samples: list[tuple[float, int]] = []
        # NOT `_stop`: `threading.Thread.join` calls `self._stop()` internally, so an attribute of that
        # name shadows the method and every join raises "TypeError: 'Event' object is not callable" -
        # after the measurement is over, losing the whole run's JSON.
        self._halt = threading.Event()

    def run(self) -> None:
        t0 = time.time()
        while not self._halt.is_set():
            self.samples.append((round(time.time() - t0, 2), healthy_sum()))
            self._halt.wait(2.0)

    def stop(self) -> None:
        self._halt.set()
        self.join(timeout=10)


def longest_stall(samples: list[tuple[float, int]], lo: float, hi: float) -> float:
    """Longest interval inside [lo, hi] in which the summed mirror count did not increase."""
    window = [(t, v) for t, v in samples if lo <= t <= hi]
    if len(window) < 2:
        return 0.0
    worst, run_start = 0.0, None
    last = window[0][1]
    for t, v in window[1:]:
        if v <= last:
            if run_start is None:
                run_start = t
            worst = max(worst, t - run_start)
        else:
            run_start = None
        last = v
    return round(worst, 1)


def writer(stop: threading.Event, start_id: int) -> None:
    """One row per hot table per second, so any stall in the mirrors is a real stall."""
    i = 0
    while not stop.is_set():
        i += 1
        for t in HOT:
            mysql("src",
                  f"INSERT INTO `{t}` (id,grp,payload,sent_ms) VALUES ({start_id + i}, {i % 16}, "
                  f"'live-{i}', 1) ON DUPLICATE KEY UPDATE grp=VALUES(grp)")
        stop.wait(1.0)


def register(pattern: str, gen: str) -> None:
    curl(["-X", "POST", f"{API}/api/v1/cdc-tasks/batch", "-H", "Content-Type: application/json",
          "-d", json.dumps({"captureId": "primary", "generation": gen, "tablePattern": pattern,
                            "targetSuffix": "_mirror"})])


def cancel_tables(tables: list[str], timeout_s: int = 120) -> int:
    """Cancel every live task for these tables, then wait until none is live.

    Without this, the previous repetition's tasks are still RUNNING against the tables this run is about to
    DROP and recreate: they see `SOURCE_TABLE_DROPPED_OR_TRUNCATED`, park in PAUSED, and - because their
    desiredState is still RUNNING - keep holding bootstrap slots. The next repetition then fails to start with
    `capture store connection admission timed out`, which looks like a product defect and is not one. This is
    the same drain step `p10b_measure.py` already does, and I left it out of the first version.

    `CANCELING` counts as settled. A task only leaves that phase when the worker entity that owns it writes the
    terminal state, so if that entity is gone (pod recycled, table dropped) the row stays `CANCELING` forever -
    observed on `dyn_h2` and `dyn_h3` with `desiredState = CANCELED`. Waiting for it would block every repetition
    for the full timeout and change nothing, and such a task no longer holds a bootstrap slot.
    """
    settled = ("CANCELED", "COMPLETED", "FAILED", "CANCELING")
    wanted = set(tables)
    cancelled = 0
    for t in all_tasks():
        if (t.get("table") or "") in wanted and t.get("phase") not in settled:
            tid = t.get("taskId")
            if tid:
                curl(["-X", "POST", f"{API}/api/v1/cdc-tasks/{tid}/cancel"])
                cancelled += 1
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        live = [t for t in all_tasks()
                if (t.get("table") or "") in wanted and t.get("phase") not in settled]
        if not live:
            break
        time.sleep(2)
    return cancelled


def wait_pekko_streaming(tables: list[str], timeout_s: int) -> dict[str, float]:
    t0 = time.time()
    done: dict[str, float] = {}
    while time.time() - t0 < timeout_s and len(done) < len(tables):
        for t in tables:
            if t in done:
                continue
            ph = phase_of(t)
            if ph == "STREAMING":
                done[t] = round(time.time() - t0, 2)
            elif ph in ("PAUSED", "FAILED"):
                # Fail fast instead of waiting out the timeout: a paused table does not self-heal.
                print(f"  WARN: {t} entered {ph} during bring-up", flush=True)
                done.setdefault(f"!{t}", -1.0)
        time.sleep(1.0)
    return done


def flink_api(path: str) -> dict:
    out = subprocess.run(["kubectl", "-n", NS, "exec", JM, "--", "curl", "-s", "-m", "10",
                          f"localhost:8081{path}"], capture_output=True, text=True).stdout
    try:
        return json.loads(out) if out.strip() else {}
    except Exception:
        return {}


def flink_cancel_jobs() -> None:
    for j in flink_api("/jobs/overview").get("jobs", []):
        if j.get("state") not in ("CANCELED", "FAILED", "FINISHED"):
            subprocess.run(["kubectl", "-n", NS, "exec", JM, "--", "curl", "-s", "-X", "PATCH",
                            f"localhost:8081/jobs/{j['jid']}?mode=cancel"], capture_output=True)
    time.sleep(5)


def submit_flink(tables: list[str], rep: int) -> None:
    """Submit one job holding |tables| pipelines, same footprint as the poison test."""
    sql = "/tmp/flink-bench/dyn_add.sql"
    lines = [
        "SET 'execution.runtime-mode' = 'streaming';",
        "SET 'execution.checkpointing.interval' = '3s';",
        "SET 'pipeline.name' = 'dyn-add';",
        "SET 'parallelism.default' = '1';",
    ]
    sid = 7510
    for t in tables:
        sid += 10
        lines += [
            f"CREATE TABLE src_{t} (id BIGINT, grp INT, payload STRING, sent_ms BIGINT, "
            "PRIMARY KEY (id) NOT ENFORCED) WITH (",
            f"  'connector'='mysql-cdc','hostname'='{os.environ['SRC_HOST']}',"
            f"'port'='{os.environ['SRC_PORT']}','username'='{os.environ['SRC_USER']}',",
            f"  'password'='{os.environ['SRC_PASS']}','database-name'='{os.environ['SRC_DB']}',"
            f"'table-name'='{t}',",
            "  'scan.startup.mode'='initial','scan.incremental.snapshot.enabled'='true',"
            # `server-time-zone` is not optional. Without it the mysql-cdc source compares the server's
            # `@@system_time_zone` offset (CST, +08:00 here) against its own default `Etc/UTC` and fails
            # inside `SourceCoordinator.start` with `ValidationException: The MySQL server has a timezone
            # offset (28800 seconds ahead of UTC) which does not match the configured timezone Etc/UTC`.
            # Flink surfaces that as `Global failure triggered by OperatorCoordinator`, which says nothing
            # about a timezone. This is also what I earlier recorded as `p9_1b` - "cause not located, path
            # abandoned" - and it was my own script missing this one option. Every working Flink script in
            # this repository sets it.
            "  'server-time-zone'='Asia/Shanghai',"
            f"'server-id'='{sid}');",
            f"CREATE TABLE sink_{t} (id BIGINT, grp INT, payload STRING, sent_ms BIGINT, "
            "PRIMARY KEY (id) NOT ENFORCED) WITH (",
            "  'connector'='jdbc',",
            f"  'url'='jdbc:mysql://{os.environ['TGT_HOST']}:{os.environ['TGT_PORT']}"
            f"/{os.environ['TGT_DB']}?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC',",
            f"  'username'='{os.environ['TGT_USER']}','password'='{os.environ['TGT_PASS']}',"
            f"'table-name'='{t}_mirror',",
            "  'sink.buffer-flush.max-rows'='1000','sink.buffer-flush.interval'='200ms',"
            "'sink.max-retries'='3');",
        ]
    lines.append("EXECUTE STATEMENT SET BEGIN")
    for t in tables:
        lines.append(f"INSERT INTO sink_{t} SELECT id, grp, payload, sent_ms FROM src_{t};")
    lines.append("END;")
    with open(sql, "w") as fh:
        fh.write("\n".join(lines) + "\n")
    with open(sql) as fh:
        subprocess.run(["kubectl", "-n", NS, "exec", "-i", JM, "--", "bash", "-c",
                        "cat > /tmp/dyn_add.sql"], stdin=fh, capture_output=True)
    subprocess.Popen(["kubectl", "-n", NS, "exec", JM, "--", "/opt/flink/bin/sql-client.sh",
                      "-f", "/tmp/dyn_add.sql"],
                     stdout=open(f"/tmp/flink-bench/results/p9_4/flink-rep{rep}.submit.log", "w"),
                     stderr=subprocess.STDOUT, start_new_session=True)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--arm", choices=["pekko", "flink"], required=True)
    ap.add_argument("--baseline-s", type=float, default=25.0)
    ap.add_argument("--after-s", type=float, default=70.0)
    ap.add_argument("--rep", type=int, default=1)
    ap.add_argument("--out", required=True)
    args = ap.parse_args()

    global HOT, NEW
    HOT = [f"{t}_r{args.rep}" for t in _BASE_HOT]
    NEW = f"{_BASE_NEW}_r{args.rep}"

    os.makedirs(os.path.dirname(args.out) or ".", exist_ok=True)
    report: dict = {"arm": args.arm, "rep": args.rep, "new_rows": NEW_ROWS,
                    "tables": HOT, "started": time.strftime("%Y-%m-%dT%H:%M:%S")}

    if args.arm == "flink":
        flink_cancel_jobs()

    # Drain the previous repetition first; see `cancel_tables` for why leaving it out poisons the next run.
    stale = cancel_tables(HOT + [NEW])
    print(f"=== [{args.arm}] cancelled {stale} task(s) left over from an earlier repetition ===", flush=True)

    print(f"=== [{args.arm}] fresh tables ===", flush=True)
    for t in HOT:
        make_pair(t, 400)
    make_pair(NEW, 0)
    print("hot mirrors:", healthy_sum(), flush=True)

    print(f"=== [{args.arm}] bring up the five hot tables ===", flush=True)
    boot0 = time.time()
    if args.arm == "pekko":
        # One at a time, deliberately. Registering all five at once makes their cold starts race, and that
        # race is a *separate* open defect (4 of 5 tasks land in PAUSED/checkpoint_rejected within seconds);
        # it has nothing to do with adding a table to a running deployment, which is what this test measures.
        done: dict[str, float] = {}
        for t in HOT:
            register(f"^{t}$", f"dyn-add-{t}-{int(time.time())}")
            step = wait_pekko_streaming([t], 180)
            if t in step:
                done[t] = round(time.time() - boot0, 2)
            else:
                print(f"  WARN: {t} did not reach STREAMING", flush=True)
        report["hot_streaming_s"] = done
        print(f"  streaming: {done}", flush=True)
        if len(done) < len(HOT):
            print("FAIL: hot tables did not all reach STREAMING", file=sys.stderr)
            return 1
    else:
        submit_flink(HOT, args.rep)
        for _ in range(80):
            if healthy_sum() >= 5 * 400:
                break
            time.sleep(3)
        print(f"  flink hot synced after {round(time.time() - boot0, 1)}s", flush=True)
    report["hot_bringup_s"] = round(time.time() - boot0, 1)

    stop = threading.Event()
    w = threading.Thread(target=writer, args=(stop, 100_000), daemon=True)
    w.start()
    sampler = Sampler()
    sampler.start()

    print(f"=== [{args.arm}] baseline {args.baseline_s:.0f}s ===", flush=True)
    time.sleep(args.baseline_s)

    # Seed the new table only now, so its seeding cannot inflate the hot mirrors.
    make_pair(NEW, NEW_ROWS)
    print(f"  new table seeded: {mysql('src', f'SELECT COUNT(*) FROM `{NEW}`')} rows", flush=True)

    print(f"=== [{args.arm}] add the sixth table ===", flush=True)
    req = time.time()
    sampler_t0 = req - (sampler.samples[-1][0] if sampler.samples else 0.0)
    if args.arm == "pekko":
        register(f"^{NEW}$", f"dyn-new-{int(time.time())}")
    else:
        # Flink has no in-place addition: cancel, resubmit with six pipelines.
        flink_cancel_jobs()
        submit_flink(HOT + [NEW], args.rep)

    first_row = synced = None
    deadline = time.time() + 420
    while time.time() < deadline:
        cnt = int(mysql("tgt", f"SELECT COUNT(*) FROM `{NEW}_mirror`") or 0)
        if first_row is None and cnt > 0:
            first_row = round(time.time() - req, 2)
            print(f"  first row at {first_row}s", flush=True)
        if args.arm == "pekko":
            if synced is None and phase_of(NEW) == "STREAMING":
                synced = round(time.time() - req, 2)
                print(f"  STREAMING at {synced}s", flush=True)
        else:
            if synced is None and cnt >= NEW_ROWS:
                synced = round(time.time() - req, 2)
                print(f"  fully synced at {synced}s", flush=True)
        if first_row is not None and synced is not None:
            break
        time.sleep(1.0)

    remaining = args.after_s - (time.time() - req)
    if remaining > 0:
        time.sleep(remaining)
    stop.set()
    sampler.stop()
    w.join(timeout=30)

    samples = [(round(t - (req - sampler_t0), 2), v) for t, v in sampler.samples]
    window = [s for s in samples if 0 <= s[0] <= args.after_s]
    if len(window) >= 2:
        report["healthy_rows_during_add"] = window[-1][1] - window[0][1]
    report["healthy_stall_s"] = longest_stall(samples, 0.0, args.after_s)
    # Ordering guard. `add_first_row_s` is "first row visible" and `add_synced_s` is "all rows visible",
    # so synced can never precede first_row. A sample that violates it was written by two processes into
    # one file (observed: `first=47.34 synced=19.94`), which is exactly the contamination that made six
    # earlier rounds unusable. Flag it here rather than letting a malformed pair reach the tables.
    if first_row is not None and synced is not None and synced < first_row:
        report["invalid"] = f"add_synced_s {synced} < add_first_row_s {first_row}: concurrent writer?"
        first_row = synced = None
    report["add_first_row_s"] = first_row
    report["add_synced_s"] = synced
    report["samples"] = samples

    with open(args.out, "w") as fh:
        json.dump(report, fh, indent=2)

    print("\n=== summary ===", flush=True)
    for k in ("hot_bringup_s", "add_first_row_s", "add_synced_s", "healthy_stall_s",
              "healthy_rows_during_add"):
        print(f"  {k}: {report.get(k)}", flush=True)
    print(f"  wrote {args.out}", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

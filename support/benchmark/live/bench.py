#!/usr/bin/env python3
"""
Head-to-head benchmark harness: Pekko CDC vs Flink CDC 3.6 (Flink 1.20).

Both arms run against the same two MySQL instances. Endpoints, credentials and the control-plane URL
all come from the environment so this file carries no cluster topology:

    SRC_HOST / SRC_PORT / SRC_DB / SRC_USER / SRC_PASS
    TGT_HOST / TGT_PORT / TGT_DB / TGT_USER / TGT_PASS
    CDC_API                      (default http://127.0.0.1:31380)

`env.example.sh` documents one working set of values; the recorded campaign used a source replica at
`:32372` and a target at `:32373` on separate hosts.
"""
import argparse
import json
import os
import random
import subprocess
import sys
import threading
import time
import urllib.request

SRC = {
    "host": os.environ.get("SRC_HOST", "127.0.0.1"),
    "port": int(os.environ.get("SRC_PORT", "3306")),
    "db": os.environ.get("SRC_DB", "pekko_cdc_runtime_acceptance"),
    "user": os.environ.get("SRC_USER", "pekko_cdc_runtime"),
    "password": os.environ["SRC_PASS"],
}
TGT = {
    "host": os.environ.get("TGT_HOST", "127.0.0.1"),
    "port": int(os.environ.get("TGT_PORT", "3306")),
    "db": os.environ.get("TGT_DB", "cdc_runtime"),
    "user": os.environ.get("TGT_USER", "cdc_control"),
    "password": os.environ["TGT_PASS"],
}
API = os.environ.get("CDC_API", "http://127.0.0.1:31380")

DDL = """CREATE TABLE `{t}` (
  id BIGINT NOT NULL,
  grp INT NOT NULL,
  payload VARCHAR(256) NOT NULL,
  sent_ms BIGINT NOT NULL,
  PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4"""


class Sql:
    """Persistent mysql CLI session (no third-party driver available on the node)."""

    def __init__(self, cfg):
        args = [
            "mysql",
            "-h", cfg["host"],
            "-P", str(cfg["port"]),
            "-u", cfg["user"],
            "-D", cfg["db"],
            "--batch",
            "--skip-column-names",
            "--connect-timeout=5",
            "-n",
        ]
        self.proc = subprocess.Popen(
            args, env={**os.environ, "MYSQL_PWD": cfg["password"]},
            stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            stderr=subprocess.PIPE, text=True, bufsize=1,
        )
        self.lock = threading.Lock()

    def q(self, sql):
        stmt = sql.strip().rstrip(";")
        with self.lock:
            try:
                self.proc.stdin.write(stmt + ";\nSELECT '__END__';\n")
                self.proc.stdin.flush()
            except BrokenPipeError:
                raise RuntimeError("mysql session died: " + self.proc.stderr.read()[:400])
            rows = []
            while True:
                line = self.proc.stdout.readline()
                if not line:
                    raise RuntimeError("mysql session died: " + self.proc.stderr.read()[:400])
                line = line.rstrip("\n")
                if line == "__END__":
                    return rows
                rows.append(line)

    def scalar(self, sql):
        rows = self.q(sql)
        return rows[0] if rows else None

    def close(self):
        try:
            self.proc.stdin.close()
            self.proc.wait(timeout=3)
        except Exception:
            self.proc.kill()


def api(path, method="GET", body=None):
    data = None
    headers = {}
    if body is not None:
        data = json.dumps(body).encode()
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(API + path, data=data, headers=headers, method=method)
    with urllib.request.urlopen(req, timeout=30) as resp:
        raw = resp.read().decode()
    return json.loads(raw) if raw.strip() else {}


def tasks_by_table():
    page = api("/api/v1/cdc-tasks?pageSize=100")
    return {t["table"]: t for t in page["items"]}


def wait_phase(table, expected=("STREAMING",), timeout=180):
    t0 = time.time()
    while time.time() - t0 < timeout:
        t = tasks_by_table().get(table)
        if t and t["phase"] in expected:
            return t, time.time() - t0
        time.sleep(0.5)
    raise TimeoutError(f"{table} did not reach {expected} in {timeout}s")


def register(gen, pattern, suffix="_mirror"):
    return api("/api/v1/cdc-tasks/batch", "POST", {
        "captureId": "primary",
        "generation": gen,
        "tablePattern": pattern,
        "targetSuffix": suffix,
    })


def ensure_table(sql, table, drop=True):
    if drop:
        sql.q(f"DROP TABLE IF EXISTS `{table}`")
    sql.q(DDL.format(t=table))


def seed(sql, table, rows, id_base=1, batch=1000):
    t0 = time.time()
    done = 0
    while done < rows:
        n = min(batch, rows - done)
        vals = []
        for i in range(n):
            rid = id_base + done + i
            vals.append(f"({rid},{rid % 97},'p-{rid:012d}','0')")
        sql.q(f"INSERT INTO `{table}` (id,grp,payload,sent_ms) VALUES " + ",".join(vals))
        done += n
    return time.time() - t0


def checksum(sql, table):
    row = sql.scalar(
        f"SELECT COUNT(*), COALESCE(BIT_XOR(CRC32(CONCAT_WS('#',id,grp,payload))),0) FROM `{table}`"
    )
    return row


class MemSampler(threading.Thread):
    def __init__(self, label):
        super().__init__(daemon=True)
        self.label = label
        self.samples = []
        self.stop = False

    def run(self):
        while not self.stop:
            try:
                out = subprocess.run(
                    ["kubectl", "-n", "bigdata-lab", "top", "pods", "--no-headers"],
                    capture_output=True, text=True, timeout=20,
                ).stdout
                total = 0
                for line in out.splitlines():
                    parts = line.split()
                    if len(parts) >= 3 and self.label in parts[0]:
                        mem = parts[2]
                        if mem.endswith("Mi"):
                            total += int(mem[:-2])
                        elif mem.endswith("Gi"):
                            total += int(float(mem[:-2]) * 1024)
                if total:
                    self.samples.append((time.time(), total))
            except Exception:
                pass
            time.sleep(3)

    def stop_it(self):
        self.stop = True
        self.join(timeout=25)
        vals = [m for _, m in self.samples]
        return {
            "samples": len(vals),
            "max_mib": max(vals) if vals else None,
            "avg_mib": round(sum(vals) / len(vals)) if vals else None,
            "series": self.samples,
        }


def burst_and_measure(src, tgt, table, target, txns, rows_per_tx, gap_ms, id_base, timeout=180):
    commits = []
    total = 0
    t_start = time.time()
    for i in range(txns):
        n = rows_per_tx if i < txns - 1 else rows_per_tx
        vals = []
        for j in range(n):
            rid = id_base + i * rows_per_tx + j
            vals.append(f"({rid},{rid % 97},'burst-{rid:012d}',{int(time.time()*1000)})")
        src.q("START TRANSACTION")
        src.q(f"INSERT INTO `{table}` (id,grp,payload,sent_ms) VALUES " + ",".join(vals))
        src.q("COMMIT")
        total += n
        commits.append((time.time(), total))
        if gap_ms:
            time.sleep(gap_ms / 1000.0)
    t_written = time.time()

    samples = []
    t0 = time.time()
    hi = id_base + total
    while time.time() - t0 < timeout:
        cnt = int(tgt.scalar(f"SELECT COUNT(*) FROM `{target}` WHERE id >= {id_base} AND id < {hi}") or 0)
        samples.append((time.time(), cnt))
        if cnt >= total:
            break
        time.sleep(0.02)
    t_done = samples[-1][0] if samples else time.time()

    latencies = []
    for commit_t, expected in commits:
        visible = next((t for t, c in samples if c >= expected), None)
        if visible is not None:
            latencies.append(max(0.0, (visible - commit_t) * 1000.0))
    latencies.sort()

    def pct(p):
        if not latencies:
            return None
        k = min(len(latencies) - 1, max(0, int(round(p / 100.0 * len(latencies))) - 1))
        return round(latencies[k], 1)

    return {
        "rows": total,
        "txns": txns,
        "write_seconds": round(t_written - t_start, 3),
        "write_rows_per_sec": round(total / max(1e-6, t_written - t_start)),
        "converge_seconds": round(t_done - t_start, 3),
        "e2e_rows_per_sec": round(total / max(1e-6, t_done - t_start)),
        "p50_ms": pct(50),
        "p95_ms": pct(95),
        "p99_ms": pct(99),
        "max_ms": round(latencies[-1], 1) if latencies else None,
        "samples": len(samples),
    }


def snapshot_measure(src, tgt, source_table, target_table, rows, register_fn, timeout=300):
    t0 = time.time()
    reg = register_fn()
    first_row_s = None
    while time.time() - t0 < timeout:
        cnt = int(tgt.scalar(f"SELECT COUNT(*) FROM `{target_table}`") or 0)
        if cnt > 0 and first_row_s is None:
            first_row_s = time.time() - t0
        if cnt >= rows:
            break
        time.sleep(0.1)
    complete_s = time.time() - t0
    src_cs = checksum(src, source_table)
    tgt_cs = checksum(tgt, target_table)
    return {
        "rows": rows,
        "first_row_seconds": round(first_row_s, 3) if first_row_s else None,
        "complete_seconds": round(complete_s, 3),
        "rows_per_sec": round(rows / max(1e-6, complete_s)),
        "checksum_equal": src_cs == tgt_cs,
        "source_checksum": src_cs,
        "target_checksum": tgt_cs,
        "register_response": reg,
    }


def cmd_fixtures(args):
    src, tgt = Sql(SRC), Sql(TGT)
    tables = ["bench_a_stream", "bench_a_snap", "bench_b_stream", "bench_b_snap"]
    for t in tables:
        ensure_table(src, t)
        ensure_table(tgt, t + "_mirror")
    print(json.dumps({"ok": True, "tables": tables}))


def cmd_seed(args):
    src = Sql(SRC)
    secs = seed(src, args.table, args.rows, id_base=args.id_base)
    print(json.dumps({"table": args.table, "rows": args.rows, "seconds": round(secs, 3),
                      "rows_per_sec": round(args.rows / max(1e-6, secs))}))


def cmd_pekko(args):
    src, tgt = Sql(SRC), Sql(TGT)
    mem = MemSampler("pekko-cdc")
    mem.start()
    out = {"arm": "pekko", "table": args.table}
    try:
        if args.mode == "snapshot":
            out["snapshot"] = snapshot_measure(
                src, tgt, args.table, args.table + "_mirror", args.rows,
                lambda: register(args.gen, f"^{args.table}$"),
            )
            out["phase"] = wait_phase(args.table)[0]["phase"]
        else:
            reg = register(args.gen, f"^{args.table}$")
            task, wait_s = wait_phase(args.table)
            out["register_response"] = reg
            out["time_to_streaming_seconds"] = round(wait_s, 3)
            time.sleep(args.settle)
            out["burst"] = burst_and_measure(
                src, tgt, args.table, args.table + "_mirror",
                args.txns, args.rows_per_tx, args.gap_ms, args.id_base,
            )
    finally:
        out["memory"] = mem.stop_it()
    print(json.dumps(out, indent=2))
    if args.out:
        with open(args.out, "w") as fh:
            json.dump(out, fh, indent=2)


def cmd_burst(args):
    """Measure an already-streaming arm (used after the Flink job is submitted)."""
    src, tgt = Sql(SRC), Sql(TGT)
    mem = MemSampler(args.pod_label)
    mem.start()
    out = {"arm": args.arm, "table": args.table}
    try:
        out["burst"] = burst_and_measure(
            src, tgt, args.table, args.table + "_mirror",
            args.txns, args.rows_per_tx, args.gap_ms, args.id_base,
            timeout=args.timeout,
        )
    finally:
        out["memory"] = mem.stop_it()
    print(json.dumps(out, indent=2))
    if args.out:
        with open(args.out, "w") as fh:
            json.dump(out, fh, indent=2)


def wait_task_streaming(table, timeout=240):
    """Poll the authoritative task store (not the lagging capture view)."""
    tgt = Sql(TGT)
    t0 = time.time()
    while time.time() - t0 < timeout:
        row = tgt.scalar(
            f"SELECT phase FROM pekko_cdc_tasks_v1 WHERE table_name = '{table}' "
            "AND desired_state = 'RUNNING' ORDER BY task_id LIMIT 1")
        if row == "STREAMING":
            return time.time() - t0
        if row in ("PAUSED", "FAILED"):
            raise RuntimeError(f"{table} stopped in phase {row}")
        time.sleep(0.5)
    raise TimeoutError(f"{table} did not reach STREAMING in {timeout}s")


def cmd_register(args):
    resp = register(args.gen, f"^{args.table}$", args.suffix)
    out = {"table": args.table, "generation": args.gen, "response": resp}
    waited = wait_task_streaming(args.table, args.timeout)
    out["time_to_streaming_seconds"] = round(waited, 3)
    print(json.dumps(out, indent=2))
    if args.out:
        with open(args.out, "w") as fh:
            json.dump(out, fh, indent=2)


def cmd_watch(args):
    """Record first-visible-row and full-convergence timestamps for one target table."""
    tgt = Sql(TGT)
    t0 = time.time()
    first = None
    rows = 0
    while time.time() - t0 < args.timeout:
        rows = int(tgt.scalar(f"SELECT COUNT(*) FROM `{args.table}`") or 0)
        if rows > 0 and first is None:
            first = time.time() - t0
        if args.rows and rows >= args.rows:
            break
        time.sleep(0.1)
    done = time.time() - t0
    out = {
        "table": args.table,
        "target_rows": rows,
        "first_row_seconds": round(first, 3) if first else None,
        "complete_seconds": round(done, 3),
        "rows_per_sec_from_first": round(rows / max(1e-6, done - (first or 0))),
        "rows_per_sec_total": round(rows / max(1e-6, done)),
    }
    print(json.dumps(out, indent=2))
    if args.out:
        with open(args.out, "w") as fh:
            json.dump(out, fh, indent=2)


def cmd_wait_flink(args):
    """Wait until the Flink job replicated the seeded snapshot table."""
    tgt = Sql(TGT)
    t0 = time.time()
    while time.time() - t0 < args.timeout:
        cnt = int(tgt.scalar(f"SELECT COUNT(*) FROM `{args.table}_mirror`") or 0)
        if cnt >= args.rows:
            break
        time.sleep(0.2)
    print(json.dumps({
        "table": args.table,
        "rows": args.rows,
        "complete_seconds_after_wait_start": round(time.time() - t0, 3),
        "observed_rows": int(tgt.scalar(f"SELECT COUNT(*) FROM `{args.table}_mirror`") or 0),
    }))


def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)

    sub.add_parser("fixtures").set_defaults(fn=cmd_fixtures)

    s = sub.add_parser("seed")
    s.add_argument("--table", required=True)
    s.add_argument("--rows", type=int, default=128000)
    s.add_argument("--id-base", type=int, default=1)
    s.set_defaults(fn=cmd_seed)

    s = sub.add_parser("pekko")
    s.add_argument("--mode", choices=["snapshot", "stream"], required=True)
    s.add_argument("--table", required=True)
    s.add_argument("--gen", required=True)
    s.add_argument("--rows", type=int, default=128000)
    s.add_argument("--txns", type=int, default=37)
    s.add_argument("--rows-per-tx", type=int, default=135)
    s.add_argument("--gap-ms", type=float, default=5)
    s.add_argument("--id-base", type=int, default=1_000_000)
    s.add_argument("--settle", type=float, default=3)
    s.add_argument("--out")
    s.set_defaults(fn=cmd_pekko)

    s = sub.add_parser("burst")
    s.add_argument("--arm", required=True)
    s.add_argument("--table", required=True)
    s.add_argument("--pod-label", default="flink-bench")
    s.add_argument("--txns", type=int, default=37)
    s.add_argument("--rows-per-tx", type=int, default=135)
    s.add_argument("--gap-ms", type=float, default=5)
    s.add_argument("--id-base", type=int, default=1_000_000)
    s.add_argument("--timeout", type=float, default=180)
    s.add_argument("--out")
    s.set_defaults(fn=cmd_burst)

    s = sub.add_parser("register")
    s.add_argument("--table", required=True)
    s.add_argument("--gen", required=True)
    s.add_argument("--suffix", default="_mirror")
    s.add_argument("--timeout", type=float, default=240)
    s.add_argument("--out")
    s.set_defaults(fn=cmd_register)

    s = sub.add_parser("watch")
    s.add_argument("--table", required=True)
    s.add_argument("--rows", type=int, default=0)
    s.add_argument("--timeout", type=float, default=300)
    s.add_argument("--out")
    s.set_defaults(fn=cmd_watch)

    s = sub.add_parser("wait-flink")
    s.add_argument("--table", required=True)
    s.add_argument("--rows", type=int, default=128000)
    s.add_argument("--timeout", type=float, default=300)
    s.set_defaults(fn=cmd_wait_flink)

    args = p.parse_args()
    args.fn(args)


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Isolate the raw target-side cost of one Pekko-style batch commit.

Pekko commits each batch as ONE transaction containing the row upserts plus the
`pekko_sync_cdc_group_ledger` receipt. This measures exactly that shape (without any
Pekko overhead) so the observed ~150 ms batch latency can be split into
"database cannot go faster" versus "Pekko adds the rest".
"""
import os
import time

import subprocess

TGT = {
    "host": os.environ.get("TGT_HOST", "127.0.0.1"),
    "port": os.environ.get("TGT_PORT", "3306"),
    "user": os.environ.get("TGT_USER", "cdc_control"),
    "password": os.environ["TGT_PASS"],
    "db": os.environ.get("TGT_DB", "cdc_runtime"),
}

TABLES = ["ledger_probe_source", "ledger_probe_plain"]


def session():
    args = [
        "mysql", "-h", TGT["host"], "-P", TGT["port"], "-u", TGT["user"],
        "-D", TGT["db"], "--batch", "--skip-column-names", "-n",
    ]
    return subprocess.Popen(args, env={**os.environ, "MYSQL_PWD": TGT["password"]},
                            stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                            stderr=subprocess.PIPE, text=True, bufsize=1)


def run(proc, sql):
    proc.stdin.write(sql.strip().rstrip(";") + ";\nSELECT '__END__';\n")
    proc.stdin.flush()
    out = []
    while True:
        line = proc.stdout.readline()
        if not line:
            raise RuntimeError(proc.stderr.read()[:400])
        line = line.rstrip("\n")
        if line == "__END__":
            return out
        out.append(line)


def setup(proc):
    run(proc, "DROP TABLE IF EXISTS ledger_probe_plain")
    run(proc, "DROP TABLE IF EXISTS ledger_probe_ledger")
    for t in TABLES:
        run(proc, f"""CREATE TABLE `{t}` (
            id BIGINT NOT NULL PRIMARY KEY,
            grp INT NOT NULL,
            payload VARCHAR(256) NOT NULL,
            sent_ms BIGINT NOT NULL) ENGINE=InnoDB""")
    run(proc, """CREATE TABLE IF NOT EXISTS ledger_probe_ledger (
        group_id VARCHAR(64) NOT NULL PRIMARY KEY,
        applied_at BIGINT NOT NULL) ENGINE=InnoDB""")


def batch_values(base, rows):
    return ",".join(
        f"({base + i},{i % 97},'payload-{base + i}-xxxxxxxxxxxxxxxxxxxxxxxx',{int(time.time()*1000)})"
        for i in range(rows))


def timeit(proc, label, rows, with_ledger, rounds=12):
    samples = []
    for r in range(rounds):
        base = 1000000 + r * 1000
        vals = batch_values(base, rows)
        run(proc, "START TRANSACTION")
        t0 = time.perf_counter()
        run(proc, f"INSERT INTO ledger_probe_plain (id,grp,payload,sent_ms) VALUES {vals} "
                  "ON DUPLICATE KEY UPDATE grp=VALUES(grp),payload=VALUES(payload)")
        if with_ledger:
            run(proc, "INSERT INTO ledger_probe_ledger (group_id,applied_at) VALUES "
                      f"('g-{r}-{rows}',{int(time.time()*1000)}) "
                      "ON DUPLICATE KEY UPDATE applied_at=VALUES(applied_at)")
        run(proc, "COMMIT")
        samples.append((time.perf_counter() - t0) * 1000.0)
    samples.sort()
    median = samples[len(samples) // 2]
    print(f"{label:38s} rows={rows:4d} median={median:7.1f} ms  min={samples[0]:6.1f}  max={samples[-1]:6.1f}")
    return median


if __name__ == "__main__":
    p = session()
    try:
        setup(p)
        print(f"target={TGT['host']}:{TGT['port']} (1 GiB limit)")
        plain10 = timeit(p, "rows only, 10-row batch", 10, False)
        ledger10 = timeit(p, "rows + ledger receipt, 10-row batch", 10, True)
        plain128 = timeit(p, "rows only, 128-row batch", 128, False)
        ledger128 = timeit(p, "rows + ledger receipt, 128-row batch", 128, True)
        print()
        print(f"ledger overhead     10 rows: {ledger10 - plain10:6.1f} ms")
        print(f"ledger overhead    128 rows: {ledger128 - plain128:6.1f} ms")
        print(f"row-count scaling  10 -> 128: {ledger128 - ledger10:6.1f} ms for 118 extra rows")
    finally:
        p.stdin.close()
        p.wait(timeout=5)

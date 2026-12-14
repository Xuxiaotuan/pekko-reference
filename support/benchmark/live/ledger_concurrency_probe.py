#!/usr/bin/env python3
"""Measure whether ledger lookup latency inflates under concurrency.

Isolation says one lookup is 1.3 ms, yet the engine records ~30 ms per segment for the same
call. If four concurrent sessions reproduce the inflation, the cost is contention rather than
query shape, and removing the query only relocates the wait.
"""
import os
import subprocess
import threading
import time

TGT = dict(
    host=os.environ.get("TGT_HOST", "127.0.0.1"),
    port=os.environ.get("TGT_PORT", "3306"),
    user=os.environ.get("TGT_USER", "cdc_control"),
    password=os.environ["TGT_PASS"],
    db=os.environ.get("TGT_DB", "cdc_runtime"),
)


def session():
    args = ["mysql", "-h", TGT["host"], "-P", TGT["port"], "-u", TGT["user"],
            "-D", TGT["db"], "--batch", "--skip-column-names", "-n"]
    return subprocess.Popen(args, env={**os.environ, "MYSQL_PWD": TGT["password"]},
                            stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                            stderr=subprocess.PIPE, text=True, bufsize=1)


def run(proc, sql):
    proc.stdin.write(sql.strip().rstrip(";") + ";\nSELECT '__END__';\n")
    proc.stdin.flush()
    while True:
        line = proc.stdout.readline()
        if not line:
            raise RuntimeError(proc.stderr.read()[:400])
        if line.rstrip("\n") == "__END__":
            return


def worker(barrier, sql, rounds, out, idx):
    p = session()
    try:
        barrier.wait()
        samples = []
        for _ in range(rounds):
            t0 = time.perf_counter()
            run(p, sql)
            samples.append((time.perf_counter() - t0) * 1000.0)
        samples.sort()
        out[idx] = samples[len(samples) // 2]
    finally:
        p.stdin.close()
        p.wait(timeout=5)


def main():
    p = session()
    p.stdin.write("SELECT group_id FROM pekko_sync_cdc_group_ledger LIMIT 106;\nSELECT '__END__';\n")
    p.stdin.flush()
    ids = []
    while True:
        line = p.stdout.readline().rstrip("\n")
        if line == "__END__":
            break
        ids.append(line)
    p.stdin.close(); p.wait(timeout=5)

    inlist = ",".join(f"'{i}'" for i in ids)
    sql = f"SELECT group_id, evidence FROM pekko_sync_cdc_group_ledger WHERE group_id IN ({inlist})"

    for conc in (1, 2, 4, 8):
        barrier = threading.Barrier(conc)
        out = [0.0] * conc
        threads = [threading.Thread(target=worker, args=(barrier, sql, 12, out, k)) for k in range(conc)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        print(f"concurrency={conc}  median per-call = " + ", ".join(f"{v:.1f}ms" for v in out))


if __name__ == "__main__":
    main()

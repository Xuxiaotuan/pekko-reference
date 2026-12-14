#!/usr/bin/env python3
"""Compare ledger lookup shapes against the live target DB.

The apply engine's hot path issues `SELECT group_id, evidence ... WHERE group_id IN (...)`
for every batch segment. This measures whether the `evidence` payload or the lookup itself
is what costs ~30 ms per segment.
"""
import os
import subprocess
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
    out = []
    while True:
        line = proc.stdout.readline()
        if not line:
            raise RuntimeError(proc.stderr.read()[:500])
        line = line.rstrip("\n")
        if line == "__END__":
            return out
        out.append(line)


def sample_ids(proc, n):
    ids = run(proc, f"SELECT group_id FROM pekko_sync_cdc_group_ledger LIMIT {n}")
    return [i for i in ids if i]


def timeit(proc, label, sql, rounds=10):
    samples = []
    for _ in range(rounds):
        t0 = time.perf_counter()
        run(proc, sql)
        samples.append((time.perf_counter() - t0) * 1000.0)
    samples.sort()
    print(f"{label:52s} median={samples[len(samples)//2]:7.2f} ms  min={samples[0]:6.2f}")
    return samples[len(samples) // 2]


def main():
    p = session()
    try:
        total = run(p, "SELECT COUNT(*) FROM pekko_sync_cdc_group_ledger")[0]
        avg = run(p, "SELECT AVG(OCTET_LENGTH(evidence)) FROM pekko_sync_cdc_group_ledger")[0]
        print(f"ledger rows={total}  avg evidence bytes={avg}")

        ids = sample_ids(p, 106)
        inlist = ",".join(f"'{i}'" for i in ids)
        absent = [f"no-such-group-{k}" for k in range(106)]
        abslist = ",".join(f"'{i}'" for i in absent)

        print()
        timeit(p, "PK lookup 106 ids, group_id only (hit)", f"SELECT group_id FROM pekko_sync_cdc_group_ledger WHERE group_id IN ({inlist})")
        timeit(p, "PK lookup 106 ids, group_id + evidence (hit)", f"SELECT group_id, evidence FROM pekko_sync_cdc_group_ledger WHERE group_id IN ({inlist})")
        timeit(p, "PK lookup 106 ids, group_id only (miss)", f"SELECT group_id FROM pekko_sync_cdc_group_ledger WHERE group_id IN ({abslist})")
        timeit(p, "PK lookup 106 ids, group_id + evidence (miss)", f"SELECT group_id, evidence FROM pekko_sync_cdc_group_ledger WHERE group_id IN ({abslist})")
    finally:
        p.stdin.close()
        p.wait(timeout=5)


if __name__ == "__main__":
    main()

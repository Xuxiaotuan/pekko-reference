"""Run after the jobs stop, in the generated Flink bundle with env.sh sourced."""

import hashlib
import json
import re
from datetime import datetime
from pathlib import Path
from contextlib import closing

import bench


def fingerprint(db, table):
    count, crc = map(int, bench.checksum(db, table).split("\t"))
    sha = hashlib.sha256()
    rows = db.q(f"SELECT id,grp,HEX(payload),sent_ms FROM `{table}` ORDER BY id")
    if len(rows) != count:
        raise ValueError(f"{table} changed during verification")
    for row in rows:
        sha.update((row + "\n").encode("ascii"))
    return {"rows": count, "crc32_xor": crc, "sha256": sha.hexdigest()}


def main():
    prefix = Path(__file__).resolve().parent.name
    if not re.fullmatch(r"f[0-9a-f]{8}", prefix):
        raise ValueError("run inside generated bundle")
    cases = {f"p{p}_r{r}": 128000 for p in (1, 2, 4) for r in range(1, 4)}
    cases.update({f"multi1_{r}": 20000 for r in range(1, 5)})
    for cell, n in [("burst", 37), ("stress", 148)]:
        cases.update({f"{cell}{r}": (15 + n) * 135 for r in range(1, 4)})
    checks = []
    with closing(bench.Sql(bench.SRC)) as src, closing(bench.Sql(bench.TGT)) as tgt:
        for case, n in cases.items():
            table = prefix + "_" + case
            a = fingerprint(src, table)
            b = fingerprint(tgt, table + "_mirror")
            checks.append(
                dict(
                    table=table,
                    expected_rows=n,
                    source=a,
                    target=b,
                    match=a == b and a["rows"] == n,
                )
            )
    print(
        json.dumps(
            dict(verified_at=datetime.now().astimezone().isoformat(), checks=checks),
            indent=2,
        )
    )
    if not all(c["match"] for c in checks):
        raise SystemExit(1)


if __name__ == "__main__":
    main()

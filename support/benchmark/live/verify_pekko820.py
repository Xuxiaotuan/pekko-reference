"""After all trials stop, source ../env.sh and run python3 verify_pekko820.py RUN_DIR."""

import hashlib
import json
import re
import sys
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


def cases(root):
    tables = {}
    for mode, reps, n in [
        ("snapshot", 6, 128000),
        ("multi", 1, 20000),
        ("burst", 3, 7020),
        ("stress", 3, 22005),
    ]:
        for rep in range(1, reps + 1):
            path = root / f"{mode}{rep}.jsonl"
            events = [json.loads(line) for line in path.read_text().splitlines()]
            prefix = events[0]["prefix"]
            if (
                not re.fullmatch("bench_r[0-9a-f]{12}", prefix)
                or events[0]["mode"] != mode
                or events[-1].get("done") != mode
            ):
                raise ValueError(path)
            for i in range(4 if mode == "multi" else 1):
                tables[f"{prefix}_{i}"] = n
    if len(tables) != 16:
        raise ValueError("need 16 distinct pairs")
    return tables


def main():
    root = Path(sys.argv[1])
    tables = cases(root)
    checks = []
    with closing(bench.Sql(bench.SRC)) as src, closing(bench.Sql(bench.TGT)) as tgt:
        for table, n in tables.items():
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
    with (root / "checksums.json").open("x") as out:
        json.dump(
            dict(verified_at=datetime.now().astimezone().isoformat(), checks=checks),
            out,
            indent=2,
        )
        out.write("\n")
    if not all(c["match"] for c in checks):
        raise SystemExit(1)


if __name__ == "__main__":
    main()

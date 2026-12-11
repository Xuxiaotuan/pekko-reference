#!/usr/bin/env python3
"""Query the control database (and the source catalog) without fighting shell quoting.

Why this file exists: `cold10k.sh` defined its mysql wrapper without `-e`, so mysql took every statement as a
*database name* and the run reported "Identifier name 'SELECT ...' is too long" for all of its counts. That is
the worst failure mode for a measurement - an empty result that is indistinguishable from "no rows". Nesting
SQL through `ssh '...'` then `bash -c "..."` then a python `-c` string adds three quoting layers, which
produced two more escaping bugs the same evening. So every read goes through this file.

Usage: ./cold10k_query.py [prefix]     (default prefix: cold)
"""
from __future__ import annotations

import os
import subprocess
import sys


def mysql(sql: str, which: str = "tgt") -> list[list[str]]:
    p = {"src": "SRC", "tgt": "TGT", "state": "STATE"}[which]
    cmd = ["mysql", "-N", "-B",
           "-h", os.environ[f"{p}_HOST"], "-P", os.environ[f"{p}_PORT"],
           "-u", os.environ[f"{p}_USER"], "-p" + os.environ[f"{p}_PASS"],
           "-D", os.environ[f"{p}_DB"], "-e", sql]
    out = subprocess.run(cmd, capture_output=True, text=True)
    if out.returncode != 0:
        sys.stderr.write(out.stderr)
    return [line.split("\t") for line in (out.stdout or "").strip().splitlines() if line]


def one(sql: str, which: str = "tgt") -> str:
    rows = mysql(sql, which)
    return rows[0][0] if rows and rows[0] else "?"


def main(prefix: str) -> int:
    like = prefix.replace("_", "\\_") + "%"

    src_n = one(f"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='{os.environ['SRC_DB']}' "
                f"AND table_name REGEXP '^{prefix}_[0-9]{{5}}$'", "src")
    tgt_n = one(f"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='{os.environ['TGT_DB']}' "
                f"AND table_name REGEXP '^{prefix}_[0-9]{{5}}_mirror$'")
    print(f"source tables {prefix}_NNNNN        {src_n}")
    print(f"target mirrors {prefix}_NNNNN_mirror {tgt_n}")
    print(f"catalog rows (all)                 {one('SELECT COUNT(*) FROM pekko_cdc_tasks_v1', 'state')}")
    prefix_n = one("SELECT COUNT(*) FROM pekko_cdc_tasks_v1 WHERE table_name LIKE '%s'" % like, "state")
    print("catalog rows (prefix %s_)      %s" % (prefix, prefix_n))

    print("phase histogram")
    for row in mysql(f"SELECT phase, COUNT(*) FROM pekko_cdc_tasks_v1 "
                     f"WHERE table_name LIKE '{like}' GROUP BY phase ORDER BY 2 DESC", "state"):
        print(f"  {row[0]:16} {row[1] if len(row) > 1 else ''}")

    print("a few newest rows")
    for row in mysql(f"SELECT table_name, phase, IFNULL(failure_code,'-'), observed_at "
                     f"FROM pekko_cdc_tasks_v1 WHERE table_name LIKE '{like}' "
                     f"ORDER BY observed_at DESC LIMIT 5", "state"):
        print("  " + "  ".join(row))
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1] if len(sys.argv) > 1 else "cold"))

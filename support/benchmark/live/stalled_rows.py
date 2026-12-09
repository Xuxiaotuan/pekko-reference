#!/usr/bin/env python3
"""Show the rows that stopped, with their detail, for a table prefix.

`cold10k_query.py` gives the histogram; this gives the *reason* for the handful that did not queue. Kept
separate because the interesting field (`failure_detail`) is long enough to make the histogram unreadable.
"""
from __future__ import annotations

import os
import subprocess
import sys


def mysql(sql: str) -> list[list[str]]:
    cmd = ["mysql", "-N", "-B",
           "-h", os.environ["TGT_HOST"], "-P", os.environ["TGT_PORT"],
           "-u", os.environ["TGT_USER"], "-p" + os.environ["TGT_PASS"],
           "-D", os.environ["TGT_DB"], "-e", sql]
    out = subprocess.run(cmd, capture_output=True, text=True)
    if out.returncode != 0:
        sys.stderr.write(out.stderr)
    return [line.split("\t") for line in (out.stdout or "").strip().splitlines() if line]


def main(prefix: str) -> int:
    like = prefix.replace("_", "\\_") + "%"
    rows = mysql(
        "SELECT table_name, phase, IFNULL(failure_code,'-'), IFNULL(failure_detail,'-') "
        f"FROM pekko_cdc_tasks_v1 WHERE table_name LIKE '{like}' "
        "AND phase NOT IN ('QUEUED','STREAMING') ORDER BY table_name LIMIT 40")
    print(f"{len(rows)} row(s) not QUEUED/STREAMING")
    for r in rows:
        print(f"  {r[0]:14} {r[1]:10} {r[2]}")
        if len(r) > 3 and r[3] != "-":
            print(f"      {r[3][:220]}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1] if len(sys.argv) > 1 else "cold"))

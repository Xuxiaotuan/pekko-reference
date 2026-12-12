"""Validate redacted Flink-only evidence and print the 10-row comparison data."""

import json
import re
from pathlib import Path
from statistics import median
import sys

root = Path(sys.argv[1]).resolve()
reps = (1, 2, 3)


def read(path):
    return json.loads((root / path).read_text())


def series(values):
    return dict(samples=values, median=median(values), lo=min(values), hi=max(values))


def require(condition, what):
    if not condition:
        raise ValueError(what)


def snapshots(par):
    ds = [read(f"p10g/rep{r}_p{par}.json") for r in reps]
    for r, d in zip(reps, ds):
        require(
            d["table"].endswith(f"_p{par}_r{r}_mirror")
            and d["target_rows"] == 128000
            and 0 < d["first_row_seconds"] <= d["complete_seconds"],
            d["table"],
        )
    return series([d["complete_seconds"] for d in ds])


def burst(cell, n):
    ds = []
    for r in reps:
        matches = list(root.glob(f"*_{cell}{r}-flink.json"))
        require(len(matches) == 1, (cell, r))
        d = read(matches[0])
        b = d["burst"]
        ds.append(d)
        require(
            b["txns"] == n
            and b["visible_rows"] == b["rows"] == 135 * n
            and b["p50_ms"] <= b["p95_ms"],
            d["table"],
        )
        mem = d["memory"]
        require(
            mem["samples"] > 0 and mem["max_mib"] == max(v for t, v in mem["series"]),
            d["table"],
        )
    return ds


def takeover(r):
    s = (root / f"take{r}.log").read_text()
    m = re.search(r"RESULT kill_to_row_ms=(\d+) write_to_row_ms=(\d+)", s)
    require(
        m
        and "source=2002 target=2002" in s
        and "victim TM:" in s
        and "pre-kill row visible" in s,
        r,
    )
    return int(m[1])


def poison(r):
    s = (root / f"poison{r}.log").read_text()
    lines = [line for line in s.splitlines() if line.startswith("t=+")]
    require(len(lines) == 9 and "DDL applied" in s and "mirrors_ready=6/6" in s, r)
    counts = [[int(x) for x in re.findall(r"_p[2-6]=(\d+)", line)] for line in lines]
    require(all(len(v) == 5 for v in counts), r)
    return dict(
        healthy_plateaus=[sum(a >= b for a, b in zip(v, v[1:])) for v in zip(*counts)],
        states=[re.search(r"job=(\w+)", line)[1] for line in lines],
        bad_counts=[int(re.search(r"p1=(\d+)", line)[1]) for line in lines],
    )


summary = {f"snapshot_p{p}_s": snapshots(p) for p in (1, 2, 4)}
m = re.search(
    r"ARM_B n=4 rows=20000 complete=4/4 elapsed_ms=(\d+)",
    (root / "multi1.log").read_text(),
)
require(m, "multi-table snapshot")
summary["multi_ms"] = int(m[1])
summary["multi_rows_per_s"] = round(80000000 / int(m[1]))
cells = {"burst": burst("burst", 37), "stress": burst("stress", 148)}
for k, ds in cells.items():
    summary[k] = {
        field: series([d["burst"][field] for d in ds])
        for field in ["write_rows_per_sec", "e2e_rows_per_sec", "p50_ms", "p95_ms"]
    }
summary["peak_mib"] = series(
    [max(d["memory"]["max_mib"] for d in pair) for pair in zip(*cells.values())]
)
summary["takeover_ms"] = series([takeover(r) for r in reps])
summary["poison"] = [poison(r) for r in reps]
reports = [read(f"dyn{r}.json") for r in reps]
for r, d in zip(reps, reports):
    require(
        d["rep"] == r
        and d["arm"] == "flink"
        and d["new_rows"] == 20000
        and 0 < d["add_first_row_s"] <= d["add_synced_s"]
        and d["healthy_rows_during_add"] > 0
        and not d.get("invalid"),
        r,
    )
summary["dynamic"] = {
    field: series([d[field] for d in reports])
    for field in ["add_first_row_s", "add_synced_s", "healthy_stall_s"]
}
checks = read("checksums.json")["checks"]
prefix = read("p10g/rep1_p1.json")["table"].split("_")[0]
expected = {f"{prefix}_p{p}_r{r}": 128000 for p in (1, 2, 4) for r in reps}
expected.update({f"{prefix}_multi1_{i}": 20000 for i in range(1, 5)})
for cell, docs in cells.items():
    for i, doc in enumerate(docs, 1):
        table = f"{prefix}_{cell}{i}"
        require(doc["table"] == table, table)
        expected[table] = doc["burst"]["rows"] + 2025
require(
    len(checks) == 19 and {c["table"] for c in checks} == set(expected),
    "missing checksum",
)
for c in checks:
    a = c["source"]
    require(
        c["match"]
        and a == c["target"]
        and a["rows"] == expected[c["table"]]
        and 0 <= a["crc32_xor"] < 2**32
        and re.fullmatch(r"[0-9a-f]{64}", a["sha256"]),
        c["table"],
    )
summary["verified_table_pairs"] = len(checks)
print(json.dumps(summary, indent=2))

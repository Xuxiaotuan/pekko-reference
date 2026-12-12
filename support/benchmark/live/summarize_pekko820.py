"""Validate the 22 completed trials and summarize comparable Pekko metrics."""

import json
import re
import sys
from pathlib import Path
from statistics import median

root = Path(sys.argv[1])
seen = set()
expected = {}


def read(mode, n):
    for i in range(1, n + 1):
        path = root / f"{mode}{i}.jsonl"
        events = [json.loads(line) for line in path.read_text().splitlines()]
        prefix = events[0]["prefix"]
        assert events[0]["mode"] == events[-1]["done"] == mode and prefix not in seen, (
            path
        )
        seen.add(prefix)
        if mode in ("snapshot", "multi", "burst", "stress"):
            for j in range(4 if mode == "multi" else 1):
                expected[f"{prefix}_{j}"] = dict(
                    snapshot=128000, multi=20000, burst=7020, stress=22005
                )[mode]
        yield events


def series(values):
    return dict(samples=values, median=median(values), lo=min(values), hi=max(values))


def one(events, k):
    (row,) = [e for e in events if k in e]
    return row


if not __debug__:
    raise RuntimeError("validation requires assertions")
snaps = [one(e, "snapshot")["snapshot"] for e in read("snapshot", 6)]
assert all(
    r["target_rows"] == 128000
    and r["checksum_equal"]
    and 0 < r["first_row_seconds"] <= r["complete_seconds"]
    for r in snaps
)
summary = {"snapshot_s": series([r["complete_seconds"] for r in snaps])}
m = one(next(read("multi", 1)), "elapsed_ms")
assert m["checksum"] == [True] * 4
summary.update(
    multi_ms=m["elapsed_ms"], multi_rows_per_s=round(80000000 / m["elapsed_ms"])
)
peaks = []
for mode, n in [("burst", 37), ("stress", 148)]:
    values = []
    peak = []
    for e in read(mode, 3):
        data = one(e, "burst")
        r = data["burst"]
        mem = one(e, "memory")["memory"]
        warm = one(e, "warmup")["warmup"]
        assert (
            data["checksum"]
            and r["visible_rows"] == r["rows"] == 135 * n
            and r["txns"] == n
            and warm["visible_rows"] == 2025
            and r["p50_ms"] <= r["p95_ms"]
        )
        assert mem["samples"] > 0 and mem["max_mib"] == max(v for _, v in mem["series"])
        values.append(r)
        peak.append(mem["max_mib"])
    summary[mode] = {
        k: series([r[k] for r in values])
        for k in ["write_rows_per_sec", "e2e_rows_per_sec", "p50_ms", "p95_ms"]
    }
    peaks.append(peak)
summary["peak_mib"] = series([max(pair) for pair in zip(*peaks)])
dyn = [one(e, "add_first_row_s") for e in read("dynamic", 3)]
assert all(
    0 < r["add_first_row_s"] <= r["add_synced_s"] and r["healthy_rows_during_add"] > 0
    for r in dyn
)
summary["dynamic"] = {
    k: series([r[k] for r in dyn])
    for k in ["add_first_row_s", "add_synced_s", "stall_s", "healthy_rows_during_add"]
}
summary["poison"] = []
for e in read("poison", 3):
    before = one(e, "before")["before"]
    after = one(e, "after")
    samples = [x for x in e if "elapsed" in x]
    assert (
        len(before) == len(after["after"]) == 6
        and len(samples) == 9
        and all(len(x["counts"]) == 5 for x in samples)
    )
    summary["poison"].append(
        dict(
            paused_s=after["paused_s"],
            bad_phase=after["after"][0].split("\t")[1],
            healthy_plateaus=[
                sum(a >= b for a, b in zip(v, v[1:]))
                for v in zip(*(r["counts"] for r in samples))
            ],
            healthy_unchanged=[
                all(
                    t[i] == before[i]
                    for t in [x["tasks"] for x in samples] + [after["after"]]
                )
                for i in range(1, 6)
            ],
            bad_counts=[x["bad_count"] for x in samples],
        )
    )
take = []
for e in read("takeover", 3):
    r = one(e, "delete_ms")
    assert (
        r["target_rows"] == 2002
        and r["checksum"]
        and r["epoch"] != one(e, "owner")["epoch"]
    )
    take.append(r)
summary["takeover_ms"] = series([r["delete_ms"] for r in take])
summary["commit_to_row_ms"] = series([r["commit_ms"] for r in take])
assert len(seen) == 22
if (root / "checksums.json").exists():
    checks = json.loads((root / "checksums.json").read_text())["checks"]
    assert len(checks) == 16 and set(expected) == {c["table"] for c in checks}
    for c in checks:
        a = c["source"]
        assert (
            c["match"]
            and a == c["target"]
            and a["rows"] == c["expected_rows"] == expected[c["table"]]
            and 0 <= a["crc32_xor"] < 2**32
            and re.fullmatch("[0-9a-f]{64}", a["sha256"])
        ), c["table"]
    summary["verified_table_pairs"] = len(checks)
print(json.dumps(summary, indent=2))

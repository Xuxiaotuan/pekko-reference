#!/usr/bin/env python3
"""Parse `CdcPaperAblationAndCeilingSpec` logs into the JSON the paper's tables are generated from.

Why this exists: the paper used to quote throughput and latency from one run, and those numbers move
by a factor of two when the machine is busy. Repeating the run and reporting `median [min..max]` makes
the spread part of the claim instead of a surprise later.

Reads every `run-*.log` in the given directory, writes `results.json` and `summary.md`.
"""
from __future__ import annotations

import json
import re
import statistics
import sys
from pathlib import Path

# The retry added an `attempt N` suffix; older logs have the bare header. Accept both, so logs kept
# from before the retry existed stay parseable.
ABLATION_HEADER = re.compile(r"=== \[PAPER-ABLATION-TABLE\](?: attempt (\d+))? ===")
ABLATION_ROW = re.compile(
    r"^\|\s*(?P<name>.+?)\s*\|\s*(?P<rps>[\d,]+)\s*rows/s\s*"
    r"\|\s*P50=\s*(?P<p50>[\d.]+)ms\s*\|\s*P95=\s*(?P<p95>[\d.]+)ms\s*"
    r"\|\s*P99=\s*(?P<p99>[\d.]+)ms\s*\|\s*StateDB_Writes=\s*(?P<writes>\d+)\s*\|"
)
CEILING_HEADER = "=== [PAPER-SHARED-LOG-CEILING] ==="
CEILING_ROW = re.compile(
    r"^\|\s*M=\s*(?P<m>\d+)\s*Domains\s*\|\s*(?P<gps>[\d,]+)\s*groups/s\s*"
    r"\|\s*(?P<mbps>[\d.]+)\s*MiB/s\s*\|\s*Append\+Cover P99=\s*(?P<p99>[\d.]+)\s*ms\s*\|"
)
SNAPSHOT = re.compile(
    r"=== \[PAPER-SNAPSHOT-SCALING\] rows=(?P<rows>[\d,]+) chunks=(?P<chunks>\d+) "
    r"planMs=(?P<plan>[\d.]+)ms scanThroughput=(?P<scan>[\d,]+) rows/s "
    r"heapBefore=(?P<hb>[\d.]+)MiB peakHeapDuring=(?P<hp>[\d.]+)MiB ==="
)


def num(text: str) -> float:
    return float(text.replace(",", ""))


def parse(log: Path) -> dict:
    """One repetition. If the ablation test retried, only the last attempt counts."""
    text = log.read_text(errors="replace")
    lines = text.splitlines()

    attempts, current, ablation = 0, -1, {}
    in_ceiling, ceiling = False, []
    snapshot = None

    for line in lines:
        m = ABLATION_HEADER.search(line)
        if m:
            attempts = int(m.group(1) or 1)
            current = attempts
            continue  # a new attempt replaces the previous table
        if CEILING_HEADER in line:
            in_ceiling, ceiling, current = True, [], -1
            continue
        if in_ceiling:
            row = CEILING_ROW.match(line.strip())
            if row:
                ceiling.append(
                    {
                        "domains": int(row.group("m")),
                        "groups_per_s": int(num(row.group("gps"))),
                        "mib_per_s": float(row.group("mbps")),
                        "p99_ms": float(row.group("p99")),
                    }
                )
                continue
            snap = SNAPSHOT.search(line)
            if snap:
                snapshot = {
                    "rows": int(num(snap.group("rows"))),
                    "chunks": int(snap.group("chunks")),
                    "plan_ms": float(snap.group("plan")),
                    "scan_rows_per_s": int(num(snap.group("scan"))),
                    "heap_before_mib": float(snap.group("hb")),
                    "heap_peak_mib": float(snap.group("hp")),
                    "heap_delta_mib": round(float(snap.group("hp")) - float(snap.group("hb")), 1),
                }
                in_ceiling = False
            continue
        if current > 0:
            row = ABLATION_ROW.match(line.strip())
            if row:
                ablation[row.group("name")] = {
                    "rows_per_s": int(num(row.group("rps"))),
                    "p50_ms": float(row.group("p50")),
                    "p95_ms": float(row.group("p95")),
                    "p99_ms": float(row.group("p99")),
                    "state_db_writes": int(row.group("writes")),
                    "attempt": current,
                }

    return {"log": log.name, "attempts": attempts, "ablation": ablation,
            "shared_log": ceiling, "snapshot": snapshot}


def pick(ablation: dict, prefix: str) -> dict | None:
    for name, row in ablation.items():
        if name.startswith(prefix):
            return row
    return None


def series(values: list[float]) -> dict:
    vals = [v for v in values if v is not None]
    if not vals:
        return {"samples": [], "n": 0}
    return {
        "samples": [round(v, 2) for v in vals],
        "n": len(vals),
        "median": round(statistics.median(vals), 2),
        "min": round(min(vals), 2),
        "max": round(max(vals), 2),
    }


def main() -> int:
    if len(sys.argv) != 2:
        print("usage: aggregate-paper-bench.py <results-dir>", file=sys.stderr)
        return 2
    out_dir = Path(sys.argv[1])
    logs = sorted(out_dir.glob("run-*.log"), key=lambda p: int(re.sub(r"\D", "", p.stem) or 0))
    if not logs:
        print(f"no run-*.log in {out_dir}", file=sys.stderr)
        return 1

    runs = [parse(p) for p in logs]

    full = [pick(r["ablation"], "Full System") for r in runs]
    sub = [pick(r["ablation"], "- SubSpan") for r in runs]
    bat = [pick(r["ablation"], "- Statement Batching") for r in runs]
    art = [pick(r["ablation"], "- Artery") for r in runs]
    coal = [pick(r["ablation"], "- Coalesced") for r in runs]

    def field(rows, key):
        return [r[key] if r else None for r in rows]

    def ratio(a, b, key="rows_per_s"):
        return [x / y if x and y else None for x, y in zip(field(a, key), field(b, key))]

    snaps = [r["snapshot"] for r in runs]

    aggregate = {
        "full_system_rows_per_s": series(field(full, "rows_per_s")),
        "full_system_p50_ms": series(field(full, "p50_ms")),
        "full_system_p99_ms": series(field(full, "p99_ms")),
        "subspan_speedup": series(ratio(full, sub)),
        "batching_speedup": series(ratio(full, bat)),
        "state_db_writes_full": series(field(full, "state_db_writes")),
        "state_db_writes_uncoalesced": series(field(coal, "state_db_writes")),
        "artery_rows_per_s": series(field(art, "rows_per_s")),
        "coalesced_rows_per_s": series(field(coal, "rows_per_s")),
        "plan_ms": series([s["plan_ms"] if s else None for s in snaps]),
        "scan_rows_per_s": series([s["scan_rows_per_s"] if s else None for s in snaps]),
        "heap_delta_mib": series([s["heap_delta_mib"] if s else None for s in snaps]),
    }

    # Shared-log scaling: repeat the ratio, since the absolute rate depends on the machine.
    ceil_ratios = []
    for r in runs:
        curve = {row["domains"]: row["groups_per_s"] for row in r["shared_log"]}
        if 1 in curve and curve[1]:
            ceil_ratios.append(max(curve.values()) / curve[1])
    aggregate["shared_log_max_ratio"] = series(ceil_ratios)

    payload = {
        "generated_by": "support/benchmark/paper/aggregate-paper-bench.py",
        "repetitions": len(runs),
        "runs": runs,
        "aggregate": aggregate,
    }
    (out_dir / "results.json").write_text(json.dumps(payload, indent=2, ensure_ascii=False))

    def fmt(key: str, unit: str = "") -> str:
        s = aggregate[key]
        if not s.get("n"):
            return "—"
        return f"`{s['median']:,.2f}{unit}` [{s['min']:,.2f} .. {s['max']:,.2f}], n={s['n']}"

    rows = [
        ("单表吞吐（`Full System`）", fmt("full_system_rows_per_s", " rows/s")),
        ("`SubSpan` 加速比", fmt("subspan_speedup", "x")),
        ("批写相对逐行加速比", fmt("batching_speedup", "x")),
        ("`Full System` P50", fmt("full_system_p50_ms", " ms")),
        ("`Full System` P99", fmt("full_system_p99_ms", " ms")),
        ("状态库写次数（`Full`）", fmt("state_db_writes_full")),
        ("状态库写次数（`- Coalesce`）", fmt("state_db_writes_uncoalesced")),
        ("`- Artery` 吞吐", fmt("artery_rows_per_s", " rows/s")),
        ("`- Coalesce` 吞吐", fmt("coalesced_rows_per_s", " rows/s")),
        ("`planChunks` 耗时", fmt("plan_ms", " ms")),
        ("并行扫描吞吐", fmt("scan_rows_per_s", " rows/s")),
        ("快照堆增量", fmt("heap_delta_mib", " MiB")),
        ("共享日志 `L` 扩展比（max / M=1）", fmt("shared_log_max_ratio", "x")),
    ]
    md = [
        f"# P10 重复采样汇总（{out_dir.name}）",
        "",
        f"`{len(runs)}` 次独立运行，每次一个完整 JVM；单次样本见 `run-*.log`，结构化数据见 `results.json`。",
        "",
        "| 指标 | 中位 [最小 .. 最大] |",
        "| :--- | :--- |",
    ]
    md += [f"| {name} | {value} |" for name, value in rows]
    md += [
        "",
        "判读约定：`结构` 量的多次样本应当完全相同；任何跨样本差异都是测量副产物，不是系统行为。",
        "`采样` 量以中位为报告值、以 `[min .. max]` 为不确定度，**不得**只引用最大值或最小值。",
        "",
    ]
    (out_dir / "summary.md").write_text("\n".join(md))

    print("\n".join(md))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

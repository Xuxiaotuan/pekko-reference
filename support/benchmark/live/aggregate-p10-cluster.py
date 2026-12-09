#!/usr/bin/env python3
"""Aggregate the P10 cluster repetitions (three runs per arm) into one JSON + markdown table.

Each repetition left a directory holding the arm's own JSON (`full_flink.sh` writes
`flink_snapshot_p1.json`, `flink_burst5k.json`, `flink_stress.json`; `full_pekko.sh` writes the
`pekko_*` equivalents). This reads them and reports median [min .. max] per scenario, which is what the
paper quotes.

Usage: aggregate-p10-cluster.py <results/p10 dir>
"""
from __future__ import annotations

import json
import statistics
import sys
from pathlib import Path

# scenario -> (filename glob prefix, field for the headline number)
SNAPSHOT = ("snapshot", "complete_seconds")
BURST = ("burst5k", "e2e_rows_per_sec")
STRESS = ("stress", "e2e_rows_per_sec")


def load(rep_dir: Path, arm: str) -> dict:
    """Only this arm's own files.

    The driver moves `results/full` into a per-rep directory, and that directory can still hold files
    from an earlier campaign, so globbing by scenario alone silently mixes the arms. Require the arm
    prefix: `flink_*` for Flink, `pekko_*` for Pekko.
    """
    out: dict[str, dict] = {}
    for name, _ in (SNAPSHOT, BURST, STRESS):
        files = sorted(rep_dir.glob(f"{arm}_*{name}*.json"))
        files = [f for f in files if "warmup" not in f.name and "register" not in f.name]
        if files:
            try:
                out[name] = json.loads(files[0].read_text())
            except json.JSONDecodeError:
                pass
        # Flink's script also records parallelism 2 and 4 snapshots; keep them separately because the
        # paper's `1.16x` claim is the matched-parallelism one, not `parallelism=1`.
        for suffix in ("p1", "p2", "p4"):
            cand = sorted(rep_dir.glob(f"{arm}_snapshot_{suffix}.json"))
            if cand:
                try:
                    out[f"snapshot_{suffix}"] = json.loads(cand[0].read_text())
                except json.JSONDecodeError:
                    pass
    return out


def series(vals: list[float]) -> dict:
    vals = [v for v in vals if v is not None]
    if not vals:
        return {"n": 0, "samples": []}
    return {
        "samples": [round(v, 3) for v in vals],
        "n": len(vals),
        "median": round(statistics.median(vals), 3),
        "min": round(min(vals), 3),
        "max": round(max(vals), 3),
    }


def peak_memory(runs: list[dict]) -> list[float]:
    """Highest resident memory seen in a repetition, over every scenario it recorded.

    `bench.py` samples the arm's own pods while a scenario runs, so the maximum across scenarios is the
    closest thing to the "resident memory" figure the paper quotes.
    """
    vals = []
    for r in runs:
        peaks = []
        for key, doc in r.items():
            if not isinstance(doc, dict):
                continue
            mem = doc.get("memory") or {}
            if isinstance(mem.get("max_mib"), (int, float)):
                peaks.append(float(mem["max_mib"]))
        vals.append(max(peaks) if peaks else None)
    return vals


def grab(runs: list[dict], scenario: str, field: str) -> list[float]:
    """Read one metric, wherever the recorder put it.

    `bench.py` nests burst metrics under `"burst"` (`{"burst": {"p50_ms": ...}}`) while the snapshot
    recorder writes them at the top level, and an interrupted scenario leaves `{}`. Looking in both
    places keeps a missing scenario from silently becoming a zero.
    """
    vals = []
    for r in runs:
        doc = r.get(scenario) or {}
        # `bench.py` nests by scenario: `{"burst": {...}}` for burst/stress, `{"snapshot": {...}}` for
        # snapshots. Flatten whichever wrapper is present before reading the metric.
        for wrapper in ("burst", "snapshot"):
            if isinstance(doc.get(wrapper), dict):
                doc = doc[wrapper]
                break
        vals.append(doc.get(field))
    return vals


def main() -> int:
    if len(sys.argv) != 2:
        print("usage: aggregate-p10-cluster.py <results/p10 dir>", file=sys.stderr)
        return 2
    root = Path(sys.argv[1])

    clean_snap = root.parent / "p10b" / "samples.json"
    if not clean_snap.is_file():
        clean_snap = root / "p10b" / "samples.json"

    arms = {}
    for arm in ("flink", "pekko"):
        runs = []
        for rep in sorted(root.glob(f"{arm}-rep*")):
            if rep.is_dir():
                runs.append({"dir": rep.name, **load(rep, arm)})
        arms[arm] = runs

    agg = {}
    for arm, runs in arms.items():
        agg[arm] = {
            "reps": [r["dir"] for r in runs],
            "snapshot_complete_s": series(grab(runs, "snapshot", "complete_seconds")),
            "snapshot_rows_per_s": series(grab(runs, "snapshot", "rows_per_sec_total")
                                   if any(grab(runs, "snapshot", "rows_per_sec_total"))
                                   else grab(runs, "snapshot", "rows_per_sec")),
            "snapshot_first_row_s": series(grab(runs, "snapshot", "first_row_seconds")),
            "snapshot_p1_complete_s": series(grab(runs, "snapshot_p1", "complete_seconds")),
            "snapshot_p4_complete_s": series(grab(runs, "snapshot_p4", "complete_seconds")),
            "snapshot_p4_first_row_s": series(grab(runs, "snapshot_p4", "first_row_seconds")),
            "burst_e2e_rows_per_s": series(grab(runs, "burst5k", "e2e_rows_per_sec")),
            "burst_write_rows_per_s": series(grab(runs, "burst5k", "write_rows_per_sec")),
            "burst_p50_ms": series(grab(runs, "burst5k", "p50_ms")),
            "burst_p95_ms": series(grab(runs, "burst5k", "p95_ms")),
            "stress_e2e_rows_per_s": series(grab(runs, "stress", "e2e_rows_per_sec")),
            "stress_write_rows_per_s": series(grab(runs, "stress", "write_rows_per_sec")),
            "stress_converge_s": series(grab(runs, "stress", "converge_seconds")),
            "stress_p50_ms": series(grab(runs, "stress", "p50_ms")),
            "stress_p95_ms": series(grab(runs, "stress", "p95_ms")),
            "stress_complete_s": series(grab(runs, "stress", "complete_seconds")),
            "peak_memory_mib": series(peak_memory(runs)),
        }

    # Override Pekko's snapshot figures with the clean measurement when it exists. Provenance matters:
    # the campaign numbers include queue wait and are not comparable to Flink's.
    if clean_snap.is_file():
        try:
            samples = [s for s in json.loads(clean_snap.read_text()) if s.get("to_streaming_s")]
        except Exception:
            samples = []
        if samples:
            agg["pekko"]["snapshot_complete_s"] = series([s["to_streaming_s"] for s in samples])
            agg["pekko"]["snapshot_first_row_s"] = series([s["first_row_s"] for s in samples])
            agg["pekko"]["snapshot_source"] = "p10b (clean: slots drained, queue time excluded)"

    # Ratios on the medians, since that is how the paper states them.
    def med(arm: str, key: str):
        v = agg[arm][key].get("median")
        return v if v else None

    ratios = {}
    for key, label in (
        ("snapshot_complete_s", "snapshot_time_flink_over_pekko"),
        ("snapshot_p4_complete_s", "snapshot_p4_flink_over_pekko"),
        ("stress_p50_ms", "stress_p50_flink_over_pekko"),
        ("stress_p95_ms", "stress_p95_flink_over_pekko"),
        ("stress_e2e_rows_per_s", "stress_throughput_pekko_over_flink"),
    ):
        f, p = med("flink", key), med("pekko", key)
        if f and p:
            ratios[label] = round(f / p, 3)
    payload = {"repetitions": {a: len(r) for a, r in arms.items()}, "arms": arms, "ratios": ratios}
    (root / "cluster-results.json").write_text(json.dumps(payload, indent=2))

    def cell(arm: str, key: str, unit: str = "") -> str:
        s = agg[arm][key]
        if not s.get("n"):
            return "—"
        return f"`{s['median']:,.2f}{unit}` [{s['min']:,.2f} .. {s['max']:,.2f}], n={s['n']}"

    lines = [
        f"# P10 集群重复汇总（{root.name}）",
        "",
        f"每臂 {payload['repetitions']} 次；数值为中位 [最小 .. 最大]。",
        "",
        "| 场景 | Pekko CDC | Flink CDC | 比值 |",
        "| :--- | :--- | :--- | :--- |",
        f"| 128k 快照，Flink `parallelism=1` | {cell('pekko', 'snapshot_complete_s', ' s')} | {cell('flink', 'snapshot_p1_complete_s', ' s')} | {ratios.get('snapshot_time_flink_over_pekko', '—')}x |",
        f"| 128k 快照，**Flink `parallelism=4`** | {cell('pekko', 'snapshot_complete_s', ' s')} | {cell('flink', 'snapshot_p4_complete_s', ' s')} | {ratios.get('snapshot_p4_flink_over_pekko', '—')}x |",
        f"| 128k 快照首行（Flink `p1`） | {cell('pekko', 'snapshot_first_row_s', ' s')} | {cell('flink', 'snapshot_first_row_s', ' s')} | — |",
        f"| 5k 突发 端到端吞吐 | {cell('pekko', 'burst_e2e_rows_per_s', ' rows/s')} | {cell('flink', 'burst_e2e_rows_per_s', ' rows/s')} | — |",
        f"| 20k 压力 端到端吞吐 | {cell('pekko', 'stress_e2e_rows_per_s', ' rows/s')} | {cell('flink', 'stress_e2e_rows_per_s', ' rows/s')} | {ratios.get('stress_throughput_pekko_over_flink', '—')}x |",
        f"| 20k 压力 P50 | {cell('pekko', 'stress_p50_ms', ' ms')} | {cell('flink', 'stress_p50_ms', ' ms')} | {ratios.get('stress_p50_flink_over_pekko', '—')}x |",
        f"| 20k 压力 P95 | {cell('pekko', 'stress_p95_ms', ' ms')} | {cell('flink', 'stress_p95_ms', ' ms')} | {ratios.get('stress_p95_flink_over_pekko', '—')}x |",
        "",
        "比值列的口径：耗时与延迟为 `Flink / Pekko`（>1 表示 Pekko 更优），吞吐为 `Pekko / Flink`（>1 表示 Pekko 更高）。",
        "",
    ]
    (root / "cluster-summary.md").write_text("\n".join(lines))

    # Paper-format table, emitted from the same numbers so the paper never carries a hand-copied value.
    def pcell(arm: str, key: str, unit: str = "", scale: float = 1.0) -> str:
        s = agg[arm][key]
        if not s.get("n"):
            return "—"
        med, lo, hi = s["median"] * scale, s["min"] * scale, s["max"] * scale
        if s["n"] == 1 or lo == hi:
            return f"`{med:,.2f}{unit}`"
        return f"`{med:,.2f}{unit}` [`{lo:,.2f} .. {hi:,.2f}`]"

    paper = [
        "<!-- generated by support/benchmark/live/aggregate-p10-cluster.py; do not hand-edit -->",
        "",
        "| 场景 | Pekko CDC | Flink CDC 3.6 | 比值 |",
        "| :--- | ---: | ---: | :--- |",
        f"| **128,000 行全量快照**，Flink `parallelism=1` | {pcell('pekko','snapshot_complete_s',' s')}（首行 {pcell('pekko','snapshot_first_row_s',' s')}） "
        f"| {pcell('flink','snapshot_complete_s',' s')}（首行 {pcell('flink','snapshot_first_row_s',' s')}） | {ratios.get('snapshot_time_flink_over_pekko','—')}x |",
        f"| **4,995 行增量突发**（37 事务，间隔 `5 ms`） | {pcell('pekko','burst_e2e_rows_per_s',' rows/s')}，P50 {pcell('pekko','burst_p50_ms',' ms')} "
        f"| {pcell('flink','burst_e2e_rows_per_s',' rows/s')}，P50 {pcell('flink','burst_p50_ms',' ms')} | — |",
        f"| **19,980 行持续压力**（148 事务，无间隔） | {pcell('pekko','stress_e2e_rows_per_s',' rows/s')}，P50/P95 {pcell('pekko','stress_p50_ms','')} / {pcell('pekko','stress_p95_ms',' ms')} "
        f"| {pcell('flink','stress_e2e_rows_per_s',' rows/s')}，P50/P95 {pcell('flink','stress_p50_ms','')} / {pcell('flink','stress_p95_ms',' ms')} | — |",
        f"| **常驻内存峰值**（Pekko 4 Pod vs Flink 3 Pod） | {pcell('pekko','peak_memory_mib',' MiB')} | {pcell('flink','peak_memory_mib',' MiB')} | — |",
        "",
    ]

    # If the generator rate itself moved more than 25% across repetitions, the latency and throughput
    # numbers for that scenario cannot be attributed to the engine. Say so in the generated table.
    def spread(key: str) -> float:
        s = agg["flink"].get(key) or {}
        lo, hi = s.get("min"), s.get("max")
        return (hi / lo) if lo and hi else 1.0

    warnings = []
    for label, key in (("突发", "burst_write_rows_per_s"), ("压力", "stress_write_rows_per_s")):
        if spread(key) > 1.25:
            s = agg["flink"][key]
            warnings.append(
                f"> [!WARNING]\n> **{label}场景的生成速率在重复之间从 `{s['min']:,.0f}` 变动到 "
                f"`{s['max']:,.0f} rows/s`（{spread(key):.2f}x）。** 因此该场景的吞吐与 P50 差异"
                f"**不能归因于引擎**，只能作为「生成端速率区间内两臂同量级」叙述。\n"
            )
    if warnings:
        paper.append("")
        paper.extend(warnings)
    (root / "cluster-paper-table.md").write_text("\n".join(paper))
    print("\n".join(paper))
    print("\n".join(lines))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

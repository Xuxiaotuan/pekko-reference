#!/usr/bin/env python3
"""Attribute snapshot latency per phase, across pods, from `SNAPSHOT_MARK` events.

Why not the in-process timeline alone
-------------------------------------
`SNAPSHOT_TIMELINE` is emitted by the worker JVM that owns the table entity, and its deltas start at the
first phase that JVM saw. On this deployment the task API is served by the *capture* pods, so the request
is accepted (and queued) in a different process: a 128,000-row snapshot measured `8.6 s` end to end while
its in-process timeline was only `1.5 s`. The missing 7 s was the `QUEUED` wait for a snapshot permit.

`SNAPSHOT_MARK` carries an epoch millisecond per phase, so marks from both JVMs can be joined by task id.
The pods share the node's kernel clock, so the join is valid; if a deployment ever spans nodes, the
residual is bounded by the clock offset and should be measured, not assumed.

Usage: p10i_timelines.py [--since 30m] [--alias TAG] [--out FILE]
"""
from __future__ import annotations

import argparse
import json
import re
import statistics
import subprocess
import sys

ORDER = ["ACCEPTED", "SUBMITTED", "REGISTERED", "B_READY", "PLAN_START", "PLAN_DONE",
         "CHUNKS_DONE", "F_READY", "ACTIVATED", "STREAMING"]

MARK = re.compile(r"CDC event=SNAPSHOT_MARK detail=(\{.*\})\s*$")
TIMELINE = re.compile(r"CDC event=SNAPSHOT_TIMELINE detail=(\{.*\})\s*$")


def pod_logs(namespace: str, workload: str, since: str) -> str:
    """Logs from every pod behind the workload: a bootstrap can run on either worker."""
    sel = subprocess.run(["kubectl", "-n", namespace, "get", workload,
                          "-o", "jsonpath={.spec.selector.matchLabels}"],
                         capture_output=True, text=True).stdout
    label = ""
    if sel.strip():
        parts = []
        for chunk in sel.strip().strip("{}").split(","):
            k, _, v = chunk.partition(":")
            parts.append(f"{k.strip().strip(chr(34))}={v.strip().strip(chr(34))}")
        label = ",".join(parts)
    if not label:
        return subprocess.run(["kubectl", "-n", namespace, "logs", workload, f"--since={since}",
                               "--tail=-1"], capture_output=True, text=True).stdout

    raw = subprocess.run(["kubectl", "-n", namespace, "get", "pods", "-l", label, "-o", "json"],
                         capture_output=True, text=True).stdout
    names = [p["metadata"]["name"] for p in (json.loads(raw or "{}").get("items") or [])]
    out = []
    for pod in names:
        out.append(subprocess.run(["kubectl", "-n", namespace, "logs", pod, f"--since={since}",
                                   "--tail=-1"], capture_output=True, text=True).stdout)
    return "\n".join(out)


def gather(text: str):
    marks: dict[str, dict[str, int]] = {}
    totals: dict[str, dict] = {}
    for line in text.splitlines():
        m = MARK.search(line)
        if m:
            try:
                d = json.loads(m.group(1))
            except Exception:
                continue
            marks.setdefault(d["bootstrapId"], {})[d["phase"]] = int(d["atMillis"])
            continue
        t = TIMELINE.search(line)
        if t:
            try:
                d = json.loads(t.group(1))
            except Exception:
                continue
            totals[d["bootstrapId"]] = d
    return marks, totals


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--namespace", default="bigdata-lab")
    ap.add_argument("--workload", default="deploy/pekko-cdc-worker")
    ap.add_argument("--since", default="30m")
    ap.add_argument("--alias", default="")
    ap.add_argument("--out", default="")
    args = ap.parse_args()

    text = pod_logs(args.namespace, args.workload, args.since)
    marks, totals = gather(text)
    # The timeline event carries a wall clock per phase; merge it so a chain whose STREAMING mark landed in a
    # rotated log file still counts (an initialization is only useful to the analysis once it reached STREAMING).
    for bid, tl in totals.items():
        for phase, at in (tl.get("wallClock") or {}).items():
            marks.setdefault(bid, {}).setdefault(phase, int(at))
    done = [bid for bid in marks if "STREAMING" in marks[bid]]
    if not done:
        print("no completed SNAPSHOT_MARK chains found", file=sys.stderr)
        return 1

    print(f"alias={args.alias or '(none)'} completed={len(done)}")
    print("\n=== per initialization (ms between consecutive marks) ===")
    header = "".join(f"{p:>13}" for p in ORDER[1:])
    print(f"{'bootstrap(8)':<14}{'total':>8}{header}")

    rows = []
    for bid in done:
        w = marks[bid]
        present = [p for p in ORDER if p in w]
        deltas = {}
        for a, b in zip(present, present[1:]):
            deltas[b] = w[b] - w[a]
        total = w[present[-1]] - w[present[0]]
        rows.append({"bootstrapId": bid, "total": total, "deltas": deltas})
        print(f"{bid[:8]:<14}{total:>8}" + "".join(f"{deltas.get(p, '-'):>13}" for p in ORDER[1:]))

    print("\n=== per phase ===")
    print(f"{'phase':<14}{'median':>9}{'min':>9}{'max':>9}{'range':>9}{'n':>4}")
    summary = {}
    for p in ORDER[1:]:
        vals = [r["deltas"][p] for r in rows if p in r["deltas"]]
        if not vals:
            continue
        med = statistics.median(vals)
        summary[p] = {"median": med, "min": min(vals), "max": max(vals),
                      "range": max(vals) - min(vals), "n": len(vals)}
        print(f"{p:<14}{med:>9.0f}{min(vals):>9}{max(vals):>9}{max(vals)-min(vals):>9}{len(vals):>4}")

    totals_ms = [r["total"] for r in rows]
    print(f"\ntotal: median {statistics.median(totals_ms):.0f} ms "
          f"[{min(totals_ms)} .. {max(totals_ms)}] n={len(totals_ms)}")
    print("where the spread comes from (phase range, largest first):")
    for p, s in sorted(summary.items(), key=lambda kv: -kv[1]["range"]):
        print(f"  {p:<14} range {s['range']:>6} ms  median {s['median']:>6.0f} ms")

    if args.out:
        with open(args.out, "w") as fh:
            json.dump({"alias": args.alias, "rows": rows, "summary": summary}, fh, indent=2)
        print(f"\nwrote {args.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

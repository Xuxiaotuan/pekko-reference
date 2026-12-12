"""Summarize cold_progress JSONL without equating admission and streaming."""

import json
import math
import sys
from pathlib import Path


def summarize(events):
    (submit,) = [e["unix"] for e in events if e.get("event") == "submit"]
    progress = [e for e in events if "phases" in e]
    milestones = {}
    for event in progress:
        phases = event["phases"]
        bound = dict(pair.split("\t") for pair in event["capture"])
        if sum(phases.values()) == 10000:
            milestones.setdefault("catalog", event["elapsed_s"])
        if int(bound.get("CAPTURE_READY", 0)) == 10000:
            milestones.setdefault("bound", event["elapsed_s"])
        for n in (1, 100, 1000, 5000, 9000, 9900, 10000):
            if phases.get("STREAMING", 0) >= n:
                milestones.setdefault(str(n), event["elapsed_s"])
    latencies = sorted(e["observed_ms"] for e in events if "observed_ms" in e)
    return dict(
        prefix=events[0]["prefix"],
        submitted_unix=submit,
        api=[e for e in events if "api_elapsed_s" in e or "api_error" in e],
        first_observed_s=milestones,
        last=progress[-1],
        markers=[e["markers"] for e in events if "markers" in e],
        warm=[e for e in events if "missing" in e],
        distinct_observed=len({e["table"] for e in events if "observed_ms" in e}),
        nearest_rank_ms={
            str(q): latencies[math.ceil(len(latencies) * q / 100) - 1]
            for q in (50, 95, 99, 100)
            if latencies
        },
    )


if __name__ == "__main__":
    print(
        json.dumps(
            summarize(
                [
                    json.loads(line)
                    for line in Path(sys.argv[1]).read_text().splitlines()
                ]
            ),
            indent=2,
        )
    )

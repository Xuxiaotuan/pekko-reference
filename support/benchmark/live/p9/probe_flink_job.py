#!/usr/bin/env python3
"""Dump the Flink REST state of the poison job: state, vertex states, exception root, restart count."""
import json
import subprocess
import sys

JM = "deploy/flink-bench-jm"
NS = "bigdata-lab"
NAME = sys.argv[1] if len(sys.argv) > 1 else "p9q-poison"


def api(path):
    out = subprocess.run(["kubectl", "-n", NS, "exec", JM, "--", "curl", "-s", "-m", "10",
                          f"localhost:8081{path}"], capture_output=True, text=True).stdout
    return json.loads(out) if out.strip() else {}


def main():
    ov = api("/jobs/overview")
    jobs = [j for j in ov.get("jobs", []) if j.get("name") == NAME]
    if not jobs:
        print(f"no job named {NAME}")
        return 1
    j = jobs[-1]
    jid = j["jid"]
    print(f"job={jid} state={j.get('state')} restarts={j.get('restarts')}")
    detail = api(f"/jobs/{jid}")
    for v in detail.get("vertices", []):
        print(f"  vertex {v.get('name')} status={v.get('status')}")
    exc = api(f"/jobs/{jid}/exceptions")
    root = exc.get("root-exception") or ""
    print("exception_history=", len((exc.get("exceptionHistory") or {}).get("entries") or []))
    print("root=", (root.splitlines()[0] if root else "none")[:300])
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

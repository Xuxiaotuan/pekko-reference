#!/usr/bin/env python3
"""Report the phase of the dynamic-add tables, so a failed bring-up is quotable."""
import json
import os
import subprocess

API = os.environ.get("CDC_API", "http://127.0.0.1:31380")


def all_tasks():
    items, after = [], None
    while True:
        url = f"{API}/api/v1/cdc-tasks?pageSize=100" + (f"&after={after}" if after else "")
        out = subprocess.run(["curl", "-s", "-m", "20", url], capture_output=True, text=True).stdout
        try:
            doc = json.loads(out)
        except Exception:
            break
        page = doc.get("items") or []
        items += page
        after = doc.get("nextAfter")
        if not after or not page:
            break
    return items


def main():
    prefix = os.sys.argv[1] if len(os.sys.argv) > 1 else "dyn_"
    latest = {}
    for t in all_tasks():
        name = t.get("table") or ""
        if not name.startswith(prefix):
            continue
        prev = latest.get(name)
        if prev is None or (t.get("observedAt") or 0) >= (prev.get("observedAt") or 0):
            latest[name] = t
    if not latest:
        print(f"no task rows for prefix {prefix}")
        return 1
    bad = 0
    for name in sorted(latest):
        t = latest[name]
        phase, code = t.get("phase"), t.get("failureCode")
        print(f"{name:<12} {phase:<12} {code}")
        if phase not in ("STREAMING", "CANCELED", "COMPLETED"):
            bad += 1
    print(f"\n{len(latest) - bad}/{len(latest)} healthy (STREAMING/CANCELED/COMPLETED)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

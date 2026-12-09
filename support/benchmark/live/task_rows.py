#!/usr/bin/env python3
"""List the task rows for a table prefix, newest first, with the fields that explain a stall."""
import json
import sys
import urllib.request

API = "http://127.0.0.1:31380"


def all_tasks():
    items, after = [], None
    while True:
        url = f"{API}/api/v1/cdc-tasks?pageSize=100" + (f"&after={after}" if after else "")
        with urllib.request.urlopen(url, timeout=60) as r:
            doc = json.loads(r.read() or b"{}")
        page = doc.get("items") or []
        items += page
        after = doc.get("nextAfter")
        if not after or not page:
            return items


def main(prefix: str) -> int:
    items = all_tasks()
    rows = [t for t in items if (t.get("table") or "").startswith(prefix)]
    rows.sort(key=lambda t: t.get("observedAt") or 0, reverse=True)
    print(f"total rows={len(items)} matching '{prefix}'={len(rows)}")
    for t in rows[:20]:
        print(f"  {t.get('table'):10} {str(t.get('phase')):11} {str(t.get('desiredState')):9} "
              f"{str(t.get('failureCode')):24} {t.get('generation')}")
        detail = (t.get("failureDetail") or "").strip()
        if detail:
            print(f"      {detail[:150]}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1] if len(sys.argv) > 1 else "dyn_"))

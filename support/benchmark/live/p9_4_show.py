#!/usr/bin/env python3
"""Print the four dynamic-add numbers per repetition, straight from the JSON."""
import glob
import json
import os
import sys

for path in sorted(glob.glob(os.path.join(sys.argv[1] if len(sys.argv) > 1 else ".", "*-rep*.json"))):
    d = json.load(open(path))
    print(
        "%-20s stall=%-5s first=%-6s synced=%-6s rows=%-5s bringup=%-6s"
        % (
            os.path.basename(path),
            d.get("healthy_stall_s"),
            d.get("add_first_row_s"),
            d.get("add_synced_s"),
            d.get("healthy_rows_during_add"),
            d.get("hot_bringup_s"),
        )
    )

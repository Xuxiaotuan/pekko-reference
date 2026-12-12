"""Write only the data needed for a local recomputation, leaving SQL and submit logs private."""

from pathlib import Path
import re
import json
import sys

root = Path(sys.argv[1])
out = Path(sys.argv[2])
out.mkdir(mode=0o700)
for pattern in [
    "p10g/rep*_p*.json",
    "*_burst?-flink.json",
    "*_stress?-flink.json",
    "*_burst?-warmup.json",
    "*_stress?-warmup.json",
    "dyn?.json",
]:
    for f in root.glob(pattern):
        data = json.loads(f.read_text())
        s = json.dumps(data, indent=2) + "\n"
        if re.search(
            r"password|jdbc:|mysql:|token|secret|\b(?:\d{1,3}\.){3}\d{1,3}\b", s, re.I
        ):
            raise ValueError(f.name)
        dest = out / f.relative_to(root)
        dest.parent.mkdir(exist_ok=True)
        dest.write_text(s)
patterns = {
    "multi1.log": r"^(?:seeded |  flink t=|ARM_B n=)",
    "take?.log": r"^(?:seeded |  candidate |victim TM: |pre-kill row visible |killed at |marker |RESULT |source=|state )",
    "poison?.log": r"^(?:  t=\d+s mirrors_ready=|poisoning at |DDL applied|t=\+|history entries: )",
}
for pattern, allow in patterns.items():
    for f in root.glob(pattern):
        lines = []
        for line in f.read_text().splitlines():
            if not re.match(allow, line):
                continue
            line = re.sub(r"flink-bench-tm-[a-z0-9-]+", "flink-bench-tm-REDACTED", line)
            if re.search(
                r"pass|jdbc:|mysql:|token|secret|\b(?:\d{1,3}\.){3}\d{1,3}\b",
                line,
                re.I,
            ):
                raise ValueError(f.name)
            lines.append(line)
        (out / f.name).write_text("\n".join(lines) + "\n")

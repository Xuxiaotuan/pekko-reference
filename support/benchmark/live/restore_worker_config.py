#!/usr/bin/env python3
"""Restore the shipped worker parallelism settings into the live ConfigMap.

Why this is needed at all: `p2_apply_sweep.sh` snapshots the live ConfigMap at start-up and restores
that snapshot at the end. That is only safe if the snapshot was pristine. I killed a sweep mid-arm, so
the next sweep inherited an already-modified ConfigMap as its "original" and faithfully restored the
arm's settings (apply-parallelism=1, sub-span-parallelism=1) instead of the shipped ones
(apply-parallelism=4, no sub-span line). The cluster was therefore left running a degraded
configuration while looking restored - `cm-original.json` existed, the restore succeeded, and the values
were still wrong.

So the source of truth here is the repository file, not any snapshot taken from the cluster.
"""
import json
import re
import subprocess
import sys

CM = "pekko-cdc-worker-config"
KEY = "application-cdc-worker.conf"
LOCAL = "support/deploy/kubernetes/cdc-runtime/application-cdc-worker.conf"

# (pattern to find, replacement, required)
RULES = [
    (r"^(\s*)apply-parallelism\s*=\s*\S+", r"\g<1>apply-parallelism = 4", True),
    (r"^\s*sub-span-parallelism\s*=\s*\S+\n", "", False),  # absent in the shipped file
    (r"^(\s*)coalesce-ack-batches\s*=\s*\S+", r"\g<1>coalesce-ack-batches = 8", True),
]


def sh(*args):
    r = subprocess.run(args, capture_output=True, text=True)
    if r.returncode != 0:
        raise SystemExit("failed: %s\n%s" % (" ".join(args), r.stderr.strip()))
    return r.stdout


def apply_rules(text):
    out, report = text, []
    for pat, rep, required in RULES:
        new, n = re.subn(pat, rep, out, flags=re.MULTILINE)
        report.append("%s -> %d replacement(s)" % (pat[:40], n))
        if required and n == 0:
            raise SystemExit("required setting not present, refusing to guess: %s" % pat)
        out = new
    return out, report


def main(apply):
    doc = json.loads(sh("kubectl", "-n", "bigdata-lab", "get", "cm", CM, "-o", "json"))
    current = doc["data"][KEY]
    fixed, report = apply_rules(current)
    for line in report:
        print("  " + line)
    for line in fixed.splitlines():
        if "parallelism" in line or "coalesce" in line:
            print("  | " + line.strip())
    if fixed == current:
        print("already matches the shipped values")
        return 0
    if not apply:
        print("dry-run; pass --apply to write")
        return 0
    doc["data"][KEY] = fixed
    p = subprocess.run(["kubectl", "apply", "-f", "-"], input=json.dumps(doc), capture_output=True, text=True)
    if p.returncode != 0:
        raise SystemExit(p.stderr)
    print("applied. Now: kubectl -n bigdata-lab rollout restart deploy/pekko-cdc-worker")
    return 0


if __name__ == "__main__":
    raise SystemExit(main("--apply" in sys.argv))

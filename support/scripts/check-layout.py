#!/usr/bin/env python3
"""Verify repository 3-module structure, Scala package paths, and canonical documentation tree."""
from pathlib import Path
import re

root = Path(__file__).resolve().parents[2]

required_dirs = [
    "common/src/main/scala",
    "capture/src/main/scala",
    "worker/src/main/scala",
    "docs/articles",
    "docs/guide",
    "support/deploy/local",
    "support/deploy/kubernetes/cdc-runtime",
]
for rel in required_dirs:
    assert (root / rel).is_dir(), f"missing canonical directory: {rel}"

build_txt = (root / "build.sbt").read_text()
for project_id in ("pekko-cdc-common", "pekko-cdc-capture", "pekko-cdc-worker"):
    assert f'id = "{project_id}"' in build_txt, f"missing SBT project: {project_id}"

for mod in ("common", "capture", "worker"):
    scala_root = root / mod / "src/main/scala"
    for path in scala_root.rglob("*.scala"):
        text = path.read_text()
        match = re.search(r"^package\s+([\w.]+)", text, re.M)
        if match:
            package_path = match[1].replace(".", "/")
            if path.name == "package.scala":
                obj = re.search(r"^package\s+object\s+(\w+)", text, re.M)
                if obj:
                    package_path += "/" + obj[1]
            actual = path.parent.relative_to(scala_root).as_posix()
            assert actual == package_path, f"package/path mismatch in {mod}: {path}"

required_docs = [
    "README.md",
    "docs/articles/README.md",
    "docs/articles/01-why-pekko-for-resident-cdc.md",
    "docs/articles/02-source-and-recovery-contract.md",
    "docs/articles/03-real-mysql-journal-failure.md",
    "docs/articles/04-batch-to-stream-low-high.md",
    "docs/articles/05-pekko-vs-flink-cdc.md",
    "docs/guide/architecture.md",
    "docs/guide/configuration.md",
    "docs/guide/deployment.md",
]
for rel in required_docs:
    assert (root / rel).is_file(), f"missing canonical document: {rel}"

print("3-module layout, package paths, and canonical documentation tree: PASS")

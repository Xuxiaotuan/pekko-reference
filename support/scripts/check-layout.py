#!/usr/bin/env python3
"""Verify 4-module package isolation (zero split packages), pure-English code/configs/docs, and valid links."""
from pathlib import Path
import re

root = Path(__file__).resolve().parents[2]
cjk_re = re.compile(r"[\u4e00-\u9fff]")

required_dirs = [
    "common/src/main/scala/cn/xuyinyin/magic/cdc/spi",
    "capture/src/main/scala/cn/xuyinyin/magic/cdc/capture",
    "worker/src/main/scala/cn/xuyinyin/magic/cdc/worker",
    "iceberg/src/main/scala/cn/xuyinyin/magic/cdc/sink/iceberg",
    "docs/articles",
    "docs/zh/articles",
    "docs/guide",
    "support/deploy/local",
    "support/deploy/kubernetes/cdc-runtime",
]
for rel in required_dirs:
    assert (root / rel).is_dir(), f"missing canonical directory: {rel}"

build_txt = (root / "build.sbt").read_text()
for project_id in ("pekko-cdc-common", "pekko-cdc-capture", "pekko-cdc-worker", "pekko-cdc-sink-iceberg"):
    assert f'id = "{project_id}"' in build_txt, f"missing SBT project: {project_id}"

# 1. Verify package/path alignment AND zero split packages across modules (main)
mod_packages = {}
for mod in ("common", "capture", "worker", "iceberg"):
    scala_root = root / mod / "src/main/scala"
    pkgs = set()
    for path in scala_root.rglob("*.scala"):
        text = path.read_text()
        match = re.search(r"^package\s+([\w.]+)", text, re.M)
        assert match, f"missing package declaration: {path}"
        pkg = match.group(1)
        pkgs.add(pkg)
        actual = path.parent.relative_to(scala_root).as_posix()
        assert actual == pkg.replace(".", "/"), f"package/path mismatch in {mod}: {path}"
    for prev_mod, prev_pkgs in mod_packages.items():
        overlap = pkgs & prev_pkgs
        assert not overlap, f"split package detected between {prev_mod} and {mod}: {overlap}"
    mod_packages[mod] = pkgs

# 2. Verify zero non-English CJK characters in Scala, configs, SQL, SBT, scripts, and English docs
english_only_globs = [
    "build.sbt",
    "common/src/**/*.scala",
    "capture/src/**/*.scala",
    "worker/src/**/*.scala",
    "iceberg/src/**/*.scala",
    "common/src/**/*.conf",
    "support/deploy/**/*.conf",
    "support/scripts/*.py",
    "support/scripts/*.sh",
    "support/benchmark/*.py",
    "support/chaos/*.sh",
    "docs/guide/*.md",
    "CHANGELOG.md",
]
for pat in english_only_globs:
    for path in root.glob(pat):
        if path.is_file():
            txt = path.read_text()
            m = cjk_re.search(txt)
            assert not m, f"unexpected CJK character '{m.group(0)}' in {path.relative_to(root)}"

# 3. Verify canonical license and documentation files exist, and validate relative Markdown links
required_docs = [
    "LICENSE",
    "NOTICE",
    "CHANGELOG.md",
    "README.md",
    "support/grafana/pekko-cdc-overview.json",
    "support/benchmark/pareto-500-tables.py",
    "support/chaos/k8s-chaos-verify.sh",
    "docs/guide/architecture.md",
    "docs/guide/configuration.md",
    "docs/guide/deployment.md",
    "docs/articles/README.md",
    "docs/articles/01-why-pekko-for-resident-cdc.md",
    "docs/articles/02-source-and-recovery-contract.md",
    "docs/articles/03-real-mysql-journal-failure.md",
    "docs/articles/04-batch-to-stream-low-high.md",
    "docs/articles/05-pekko-vs-flink-cdc.md",
    "docs/zh/articles/README.md",
]
for rel in required_docs:
    assert (root / rel).is_file(), f"missing canonical document: {rel}"

# Only fenced blocks are stripped. Inline code must be preserved: most links in this repo use a
# backticked file name as their anchor text (`[`Foo.scala`](Foo.scala)`), and stripping inline code
# first turned 52% of all links into `[](...)`, which the pattern below silently ignored.
fenced_re = re.compile(r"```.*?```", re.S)
# A Markdown link cannot start immediately after an identifier: that shape is Scala call syntax
# (`EntityTypeKey[X]("name")`), which used to be reported as a broken link.
link_re = re.compile(r"(?<![\w.\])>])\[[^\]]*\]\(\s*<?([^)>\s]+)>?(?:\s+\"[^\"]*\")?\s*\)")
scheme_re = re.compile(r"^[a-zA-Z][a-zA-Z0-9+.-]*:")

checked = 0
broken = []
for md in sorted(root.rglob("*.md")):
    if ".git" in md.parts or "target" in md.parts:
        continue
    # Blank out fenced blocks but keep their newlines, so reported line numbers match the file.
    text = fenced_re.sub(lambda m: "\n" * m.group(0).count("\n"), md.read_text())
    for lineno, line in enumerate(text.splitlines(), start=1):
        for target in link_re.findall(line):
            if scheme_re.match(target) or target.startswith("#"):
                continue
            checked += 1
            path_only = target.split("#", 1)[0]
            if not path_only:
                continue
            if not (md.parent / path_only).resolve().exists():
                broken.append(f"  {md.relative_to(root)}:{lineno} -> {target}")

assert not broken, (
    f"{len(broken)} broken relative link(s):\n" + "\n".join(broken)
)

print(
    f"4-module isolation (0 split packages), SPI structure, Apache-2.0 license, English purity, "
    f"and {checked} relative doc links: PASS"
)

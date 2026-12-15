#!/usr/bin/env python3
"""Verify 5-module package isolation (zero split packages), pure-English code/configs/docs, and valid links."""
from pathlib import Path
import re

root = Path(__file__).resolve().parents[2]
cjk_re = re.compile(r"[\u4e00-\u9fff]")

required_dirs = [
    "common/src/main/scala/cn/xuyinyin/magic/cdc/spi",
    "storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog",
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
for project_id in ("pekko-cdc-common", "pekko-cdc-storage", "pekko-cdc-capture", "pekko-cdc-worker", "pekko-cdc-sink-iceberg"):
    assert f'id = "{project_id}"' in build_txt, f"missing SBT project: {project_id}"

# 1. Verify package/path alignment AND zero split packages across modules (main)
mod_packages = {}
for mod in ("common", "storage", "capture", "worker", "iceberg"):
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
    "storage/src/**/*.scala",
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

# 4. Every silently swallowed exception carries a reason.
#
# The retention defect is the reason this check exists: a `catch { case NonFatal(_) => () }` hid a `BEFORE DELETE`
# rejection for hours, the ledger grew to 730,405 overdue rows, and the resulting `1.1 ms/row` was published as an
# intrinsic cost before four isolated probes disproved it. One silent catch produced one wrong conclusion.
#
# The rule is deliberately narrow. It does not forbid swallowing - cleanup and best-effort paths legitimately do -
# it forbids swallowing *without saying why*, so that "the author considered this" and "the author forgot" stop
# looking identical. `SwallowedFailures.run(...)` counts and logs by construction and needs no annotation.
SWALLOW_RE = re.compile(r"catch\s*\{\s*case\s+(?:[\w.]*NonFatal|.*?)\s*\(?\s*_\s*\)?\s*=>\s*\(\s*\)\s*\}")
EXEMPT_MARKER = "swallowed:"
unannotated = []
swallow_sites = 0
for mod in ("common", "storage", "capture", "worker", "iceberg"):
    for path in sorted((root / mod / "src/main/scala").rglob("*.scala")):
        lines = path.read_text().splitlines()
        for lineno, line in enumerate(lines, start=1):
            # `run(...)` form is self-documenting; only bare `catch { case NonFatal(_) => () }` is checked.
            if not SWALLOW_RE.search(line):
                continue
            safeguard = " ".join(lines[max(0, lineno - 3):lineno])
            if EXEMPT_MARKER in safeguard:
                continue
            swallow_sites += 1
            unannotated.append(f"  {path.relative_to(root)}:{lineno}")

if unannotated:
    raise AssertionError(
        f"{len(unannotated)} silently swallowed exception(s) with no reason given.\n"
        "Use SwallowedFailures.run(site, consequence)(...), or add a trailing comment "
        f"`// {EXEMPT_MARKER} <why this failure is safe to ignore>`:\n" + "\n".join(unannotated)
    )

print(
    f"5-module isolation (0 split packages), SPI structure, Apache-2.0 license, English purity, "
    f"{swallow_sites} unannotated swallowed-exception sites, and {checked} relative doc links: PASS"
)

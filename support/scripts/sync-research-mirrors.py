#!/usr/bin/env python3
"""Keep `docs/zh/research/` in sync with the Obsidian vault the notes are written in.

The research documents are authored in an Obsidian vault and mirrored into the repository so that
relative links resolve for everyone else. The two trees sit at different depths, so a mirror that is
copied by hand drifts in one of two ways: links keep pointing at the author's absolute paths
(`file:///Users/...`), or they point at the repository through a vault-relative path that is only
correct inside the vault.

This script rewrites both forms into repository-relative links and reports any file that differs, so a
manual copy can no longer be the reason a document is wrong.

Usage:
    python3 support/scripts/sync-research-mirrors.py --vault ~/notes/2026/12        # rewrite mirrors
    python3 support/scripts/sync-research-mirrors.py --vault ~/notes/2026/12 --check # report drift
"""
from __future__ import annotations

import argparse
import os
import sys
from pathlib import Path

MIRROR_DIR = Path("docs/zh/research")

# Vault documents mirrored into the repository, by file name.
#
# The two 2026-12-10 defect notes are listed as well: they were written in the repository first and copied to
# the vault, which is the opposite direction, so without an entry here a later edit on either side would drift
# silently. The script only rewrites links, so a note that is already identical is a no-op.
MIRRORED = [
    "2026-12-06-pekko-cdc-sharded-actor-cdc-paper.md",
    "2026-12-06-pekko-cdc-roadmap.md",
    "2026-12-10-defect-cold-start-paused.md",
    "2026-12-10-admission-classification-mechanism.md",
    "2026-12-10-defect-api-unresponsive.md",
    "2026-12-10-defect-measurement-harness.md",
    "2026-12-10-p9-dynamic-add.md",
    "2026-12-10-cold10k-control-plane.md",
    "2026-12-10-defect-reconcile-unbounded.md",
    "2026-12-10-defect-reconcile-rotation.md",
]


def rewrite(text: str, vault: Path, repo: Path) -> str:
    """Point every link at the repository instead of at the author's machine."""
    out = text
    out = out.replace(f"file://{repo.as_posix().rstrip('/')}/", "../../../")
    out = out.replace(f"file://{vault.as_posix().rstrip('/')}/", "")
    # A vault-relative path to the repository (e.g. `../../../../scala-workbench/pekko-reference/x`).
    try:
        repo_from_vault = os.path.relpath(repo, vault).replace(os.sep, "/")
    except ValueError:  # different drives on Windows
        repo_from_vault = ""
    if repo_from_vault:
        out = out.replace(f"]({repo_from_vault}/", "](../../../")
    return out


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--vault", required=True, help="directory holding the authored documents")
    parser.add_argument("--repo", default=".", help="repository root (default: cwd)")
    parser.add_argument("--check", action="store_true", help="report drift instead of writing")
    args = parser.parse_args()

    vault = Path(args.vault).expanduser().resolve()
    repo = Path(args.repo).resolve()
    if not vault.is_dir():
        print(f"vault directory not found: {vault}", file=sys.stderr)
        return 2

    drifted, written = [], []
    for name in MIRRORED:
        source = vault / name
        if not source.is_file():
            print(f"skip (absent in vault): {name}")
            continue
        target = repo / MIRROR_DIR / name
        expected = rewrite(source.read_text(), vault, repo)
        actual = target.read_text() if target.is_file() else ""
        if expected == actual:
            continue
        drifted.append(name)
        if not args.check:
            target.write_text(expected)
            written.append(name)

    for name in written:
        print(f"updated {MIRROR_DIR / name}")
    if args.check and drifted:
        print(f"{len(drifted)} mirror(s) out of date: {', '.join(drifted)}", file=sys.stderr)
        return 1
    if not drifted:
        print(f"{len(MIRRORED)} research mirror(s) in sync")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

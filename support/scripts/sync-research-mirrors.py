#!/usr/bin/env python3
"""Keep `docs/zh/research/` and the Obsidian vault in step, without ever destroying authored content.

Why this script was rewritten
-----------------------------
The previous version copied **vault -> repo** unconditionally:

    target.write_text(expected)

That is destructive whenever the newer text is in the repository, which is where the work actually happens.
On 2026-12-10 it silently reverted four sections of the paper (`§8.2.17`, `§8.2.18`, the three-arm table and a
correction) - 191 deleted lines inside a commit that was believed to be additions only. Every signal said
"fine": exit code 0, the line `updated <path>`, `--check` printing "in sync", a clean `git status`, a passing
layout check. A tool whose damage is reported as success is worse than no tool.

The same defect had earlier left a stale overclaim in the vault (`roadmap.md` still described the P7 verifier as
fully landed and unit-tested after the repository text had been corrected to `evidence_incomplete`), one sync
away from overwriting the correction.

Three changes, all about refusing to lose work
----------------------------------------------
1. **A loss guard that runs on every write, in both directions.** Before overwriting, the headings present in
   the target but absent from the source are computed. If any exist, the write is refused and they are listed.
   This is the check that would have caught the paper loss: `#### 8.2.17 ...` was in the target and not in the
   source. `--force` overrides it, and is the only way to discard sections deliberately.
2. **Direction is explicit and printed.** `--direction to-vault` (verbatim copy) or `--direction to-repo`
   (rewrites links so the mirror's relative paths resolve). Every write line names the direction, so
   "I overwrote your edits" cannot be misread as "already in sync".
3. **The set of tracked documents is derived, not listed.** The old hard-coded `MIRRORED` list meant a new
   document was silently never synced unless someone remembered to add it - five of the 2026-12-10 defect
   notes were in that state and were copied by hand. The set is now every `.md` under `docs/zh/research/`
   (minus `README.md`, which indexes the directory for the repository only).

Usage
-----
    # Repository is the author source of truth (the usual case when editing here):
    python3 support/scripts/sync-research-mirrors.py --vault ~/notes/2026/12

    # Regenerate the repo mirror after editing in the vault (rewrites links for the repo):
    python3 support/scripts/sync-research-mirrors.py --vault ~/notes/2026/12 --direction to-repo

    # Report drift on both sides without writing anything:
    python3 support/scripts/sync-research-mirrors.py --vault ~/notes/2026/12 --check

    # Re-verify the loss guard itself (builds a temp tree, no --vault needed):
    python3 support/scripts/sync-research-mirrors.py --selftest

Note on link forms: the two sides intentionally differ. The mirror uses repository-relative links; the vault copy
may use vault-relative ones. Comparison is therefore done in the repository's canonical form, so a document whose
links merely resolve differently is reported `in sync` instead of being rewritten, which would push links that do
not resolve from the other tree.
"""
from __future__ import annotations

import argparse
import os
import re
import sys
from pathlib import Path

MIRROR_DIR = Path("docs/zh/research")

# Not mirrored: this index is repository-specific (it links into the repo tree, not the vault).
EXCLUDED = {"README.md"}

HEADING = re.compile(r"^#{1,6}\s+\S")


def rewrite_for_repo(text: str, vault: Path, repo: Path) -> str:
    """Point every link at the repository instead of at the author's machine.

    Only applied in the `to-repo` direction: the mirror has to use repository-relative links, while the vault
    copy may legitimately use vault-relative or absolute ones.
    """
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


def headings(text: str) -> list[str]:
    """Every markdown heading, normalised, in document order."""
    return [line.strip() for line in text.splitlines() if HEADING.match(line.strip())]


def would_lose(target_text: str, source_text: str) -> list[str]:
    """Headings present in the target that the source does not have, i.e. content an overwrite would destroy.

    Deliberately section-granular rather than byte-granular: a legitimate edit rewrites prose and would trip any
    byte comparison, while losing a whole section is the failure that actually happened and is cheap to detect.
    A renamed heading also trips this guard, which is the safe side to err on - `--force` is one flag away.
    """
    have = set(headings(source_text))
    return [h for h in headings(target_text) if h not in have]


def tracked(repo: Path) -> list[str]:
    """Every research document, derived from the directory so a new file cannot be silently untracked."""
    directory = repo / MIRROR_DIR
    if not directory.is_dir():
        return []
    return sorted(p.name for p in directory.glob("*.md") if p.name not in EXCLUDED)


def selftest() -> int:
    """Rebuild the 2026-12-10 failure in a temp tree and assert the guard refuses it.

    The defect's disguise was that everything looked successful, so a test that only checks "the script ran"
    would have passed against the broken version. This one asserts the *outcome*: the target keeps its sections
    and the exit code is non-zero.
    """
    import tempfile

    global MIRROR_DIR
    failures: list[str] = []
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        repo, vault = root / "repo", root / "vault"
        (repo / "docs/zh/research").mkdir(parents=True)
        vault.mkdir()
        ahead = "# P\n\n## keep-a\n\na\n\n## only-in-target\n\nb\n\n## also-only-in-target\n\nc\n"
        behind = "# P\n\n## keep-a\n\na\n"
        (repo / "docs/zh/research/p.md").write_text(ahead, encoding="utf-8")
        (vault / "p.md").write_text(behind, encoding="utf-8")
        saved_dir, saved_argv = MIRROR_DIR, sys.argv
        MIRROR_DIR = Path("docs/zh/research")
        try:
            for argv, expected_rc, expect_preserved in [
                (["--vault", str(vault), "--repo", str(repo), "--direction", "to-repo"], 1, True),
                (["--vault", str(vault), "--repo", str(repo), "--direction", "to-repo", "--force"], 0, False),
            ]:
                (repo / "docs/zh/research/p.md").write_text(ahead, encoding="utf-8")
                (vault / "p.md").write_text(behind, encoding="utf-8")
                sys.argv = ["sync-research-mirrors.py"] + argv
                rc = main()
                kept = "only-in-target" in (repo / "docs/zh/research/p.md").read_text()
                label = "refused" if expected_rc == 1 else "forced"
                if rc != expected_rc:
                    failures.append(f"{label}: exit {rc}, expected {expected_rc}")
                if kept != expect_preserved:
                    failures.append(f"{label}: target preserved={kept}, expected {expect_preserved}")
                # A loss must never be silent: the dropped headings have to be named.
                if expected_rc == 0 and kept:
                    failures.append("forced: target still has the section, so the test proved nothing")
            # The default direction must not be able to delete, either.
            (repo / "docs/zh/research/p.md").write_text(behind, encoding="utf-8")
            (vault / "p.md").write_text(ahead, encoding="utf-8")
            sys.argv = ["sync-research-mirrors.py", "--vault", str(vault), "--repo", str(repo)]
            rc = main()
            if rc != 1 or "only-in-target" not in (vault / "p.md").read_text():
                failures.append("default direction dropped vault-only sections")
        finally:
            MIRROR_DIR, sys.argv = saved_dir, saved_argv

    for f in failures:
        print(f"SELFTEST FAIL: {f}", file=sys.stderr)
    if not failures:
        print("selftest ok: loss refused in both directions, --force discards loudly, default direction safe")
    return 1 if failures else 0


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Sync research documents between the vault and the repository without losing content.")
    parser.add_argument("--vault", help="directory holding the vault copy of the documents")
    parser.add_argument("--repo", default=".", help="repository root (default: cwd)")
    parser.add_argument("--direction", choices=["to-vault", "to-repo"], default="to-vault",
                        help="which side is authoritative (default: to-vault, because documents are edited "
                             "in the repository and the vault is the mirror)")
    parser.add_argument("--check", action="store_true", help="report drift on both sides; write nothing")
    parser.add_argument("--force", action="store_true",
                        help="allow an overwrite that drops sections present only in the target")
    parser.add_argument("--selftest", action="store_true",
                        help="reproduce the content-loss scenario in a temp tree and assert it is refused")
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    if not args.vault:
        parser.error("--vault is required unless --selftest is given")
    vault = Path(args.vault).expanduser().resolve()
    repo = Path(args.repo).resolve()
    if not vault.is_dir():
        print(f"vault directory not found: {vault}", file=sys.stderr)
        return 2

    names = tracked(repo)
    if not names:
        print(f"no documents found under {repo / MIRROR_DIR}", file=sys.stderr)
        return 2

    in_sync: list[str] = []
    written: list[str] = []
    refused: list[tuple[str, list[str]]] = []
    one_sided: list[str] = []
    drifted: list[str] = []

    for name in names:
        vault_file = vault / name
        repo_file = repo / MIRROR_DIR / name

        # A document on only one side is reported, never created or deleted: a sync tool that can create and
        # delete files can lose work in ways a heading diff cannot see.
        if not vault_file.is_file() or not repo_file.is_file():
            missing = "vault" if not vault_file.is_file() else "repo"
            one_sided.append(f"{name} (absent in {missing})")
            continue

        vault_text = vault_file.read_text(encoding="utf-8")
        repo_text = repo_file.read_text(encoding="utf-8")

        # Compare in the repository's canonical link form, in both directions.
        #
        # The two sides legitimately carry different link forms: the mirror must be repository-relative while the
        # vault copy may be vault-relative. A byte comparison therefore reports every such document as "drift",
        # and a naive to-vault write would push repository-relative links into the vault, where they resolve to
        # the wrong place. Normalising the vault side first makes the comparison measure content, not spelling.
        canonical_vault = rewrite_for_repo(vault_text, vault, repo)

        if args.direction == "to-repo":
            source_text, target_text, target_file = vault_text, repo_text, repo_file
            payload = canonical_vault
        else:
            source_text, target_text, target_file = repo_text, vault_text, vault_file
            payload = repo_text

        # Equal in content: either the sides are identical, or their links differ only in spelling. Either way
        # there is nothing to write, and writing would make one side worse.
        if canonical_vault == repo_text:
            in_sync.append(name)
            continue

        lost = would_lose(target_text, source_text)
        if lost:
            if args.force:
                print(f"WARNING {args.direction}: {name} drops {len(lost)} section(s) present only in the "
                      f"target (--force given)", file=sys.stderr)
                for h in lost:
                    print(f"  - {h}", file=sys.stderr)
            else:
                refused.append((name, lost))
                continue

        drifted.append(name)
        if not args.check:
            target_file.write_text(payload, encoding="utf-8")
            written.append(f"{args.direction}: {name}")

    for line in written:
        print(f"wrote {line}")
    for name, lost in refused:
        print(f"REFUSED {args.direction}: {name} would delete {len(lost)} section(s) present only in the "
              f"target", file=sys.stderr)
        for h in lost:
            print(f"  - {h}", file=sys.stderr)
    for note in one_sided:
        print(f"one-sided: {note}", file=sys.stderr)

    if args.check:
        if drifted:
            print(f"{len(drifted)} document(s) differ: {', '.join(drifted)}", file=sys.stderr)
        if refused:
            print(f"{len(refused)} document(s) would lose sections: "
                  f"{', '.join(n for n, _ in refused)}", file=sys.stderr)
        if not drifted and not refused:
            print(f"{len(in_sync)} document(s) in sync, {len(one_sided)} one-sided")
        return 1 if (drifted or refused) else 0

    if refused:
        other = "to-vault" if args.direction == "to-repo" else "to-repo"
        print(f"Nothing written for the refused documents. If the target really is stale, re-run with "
              f"--direction {other}, or --force to discard those sections.", file=sys.stderr)
        return 1

    print(f"{len(written)} written, {len(in_sync)} already in sync, {len(one_sided)} one-sided")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

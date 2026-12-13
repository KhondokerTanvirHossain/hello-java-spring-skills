#!/usr/bin/env python3
"""Refuses an edit to a Liquibase changeset that is already applied (GUIDE §10, AG-N-64).

Liquibase stores a checksum per changeset. A changeset edited in place fails the start-up (or the migrate run) of every
database that applied the old text. A fix is a new changeset; when an in-place edit cannot be avoided, the changeset
names the checksums it accepts with a `--validCheckSum:` line in its header (the lines right after `--changeset`).

Usage (from the repository root, or with -C):
  python3 scripts/changeset-guard.py [-C <repo>] [--base <ref>] <dir> [<dir> ...]

What it compares: every formatted SQL changelog (first line `--liquibase formatted sql`) under a `src/main/resources/`
of the given dirs, in the working tree (tracked files and untracked ones .gitignore does not exclude), against the same
path at the merge base of HEAD and the base ref. The base ref is $CHANGELOG_BASE_REF, else origin/main, else main.
The merge base, not the ref itself: a branch that is behind the base must not be blamed for the base's own later edits.

Rules, per changeset (split on `--changeset <author>:<id>`):
  - a changeset at the base whose text changed fails, unless its new header carries `--validCheckSum:`. Whitespace-only
    changes pass (the text is compared with every space, tab and line break removed); any other change, comment lines
    included, counts (Liquibase versions differ on what the checksum covers, so the guard takes the strict view). The
    `--validCheckSum:` lines themselves are left out of the comparison.
  - a changeset at the base that is gone fails, and so does a changelog file that is gone (or moved: Liquibase's id
    includes the file path, so a moved changeset runs again).
  - new changesets and new files pass.
  - a changeset whose `--changeset` line says `runOnChange:true`, at the base and now, may change: Liquibase runs it
    again when its checksum changes, by design. One that gains the attribute with the edit is still refused (it was
    applied as a run-once changeset, and its new text would run on a database that already holds the old).
  - an XML, YAML or JSON changelog under db/changelog/ that declares a changeSet fails: this guard reads formatted SQL
    only, and P13 makes every changeset formatted SQL (the YAML files are include lists, where appending is the edit).

Not guarded: files outside src/main/resources/ (the test changelogs under src/*Test/ only ever reach a throwaway test
database) and the skill's templates/ (a template is rendered once into a new service and changes no applied
changeset; the caller simply does not pass that dir).

Output: one line per failure, `<file>: changeset <author:id> <what>`. Exit 0 clean, 1 on a failure, 3 when the default
base ref (origin/main, main) or the merge base cannot be found (a shallow clone): one `note:` line, nothing compared.
A base ref given explicitly ($CHANGELOG_BASE_REF or --base) that names no commit is a failure (exit 1), not a skip.
"""
import argparse
import os
import re
import subprocess
import sys

CHANGESET = re.compile(r"^--\s*changeset\s+(\S+?:\S+)", re.IGNORECASE)
VALID_CHECKSUM = re.compile(r"^--\s*validCheckSum\b", re.IGNORECASE)
RUN_ON_CHANGE = re.compile(r"\srunOnChange:\s*true\b", re.IGNORECASE)
FORMATTED = re.compile(r"^--\s*liquibase\s+formatted\s+sql", re.IGNORECASE)
DECLARES_CHANGESET = re.compile(r"changeSet\b")


def git(repo, *args, check=True):
    r = subprocess.run(["git", "-C", repo, *args], capture_output=True, text=True)
    if check and r.returncode != 0:
        return None
    return r.stdout


def resolves(repo, ref):
    return git(repo, "rev-parse", "--verify", "-q", ref + "^{commit}") is not None


def base_ref(repo):
    for ref in ("origin/main", "main"):
        if resolves(repo, ref):
            return ref
    return None


def guarded(path):
    return "/src/main/resources/" in "/" + path


def changesets(text):
    """Returns {author:id: (header_has_valid_checksum, run_on_change, normalised body)} and the ids in order."""
    out, order, cur, lines = {}, [], None, []

    def close():
        if cur is None:
            return
        header_valid, i = False, 1
        while i < len(lines) and (lines[i].strip() == "" or lines[i].lstrip().startswith("--")):
            if VALID_CHECKSUM.match(lines[i].strip()):
                header_valid = True
            i += 1
        norm = "".join("".join(l.split()) for l in lines if not VALID_CHECKSUM.match(l.strip()))
        key = cur
        n = 2
        while key in out:  # a repeated id: keep both, in order
            key = f"{cur}#{n}"
            n += 1
        out[key] = (header_valid, bool(RUN_ON_CHANGE.search(lines[0])), norm)
        order.append(key)

    for line in text.splitlines():
        m = CHANGESET.match(line.strip())
        if m:
            close()
            cur, lines = m.group(1), [line]
        elif cur is not None:
            lines.append(line)
    close()
    return out, order


def is_formatted(text):
    first = next((l for l in text.splitlines() if l.strip()), "")
    return bool(FORMATTED.match(first.strip()))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("-C", dest="repo", default=".")
    ap.add_argument("--base")
    ap.add_argument("dirs", nargs="+")
    args = ap.parse_args()
    repo = args.repo

    explicit = args.base or os.environ.get("CHANGELOG_BASE_REF")
    if explicit:
        if not resolves(repo, explicit):
            print(f"the base ref {explicit} (--base or CHANGELOG_BASE_REF) names no commit")
            return 1
        ref = explicit
    else:
        ref = base_ref(repo)
    if ref is None:
        print("note: no base ref (CHANGELOG_BASE_REF, origin/main or main); applied changesets not compared")
        return 3
    mb = git(repo, "merge-base", "HEAD", ref)
    if mb is None:
        print(f"note: no merge base of HEAD and {ref} (a shallow clone?); applied changesets not compared")
        return 3
    mb = mb.strip()

    dirs = [d.rstrip("/") for d in args.dirs]
    base_files = set((git(repo, "ls-tree", "-r", "--name-only", mb, "--", *dirs) or "").splitlines())
    tree = git(repo, "ls-files", "-z", "--cached", "--others", "--exclude-standard", "--", *dirs) or ""
    work_files = {p for p in tree.split("\0") if p and os.path.isfile(os.path.join(repo, p))}

    failures = []
    for path in sorted(work_files):
        if re.search(r"/db/changelog/.*\.(xml|ya?ml|json)$", path) and guarded(path):
            with open(os.path.join(repo, path), encoding="utf-8", errors="replace") as fh:
                if DECLARES_CHANGESET.search(fh.read()):
                    failures.append(f"{path}: declares a changeSet; changesets are formatted SQL (P13), which this guard reads")

    for path in sorted(base_files | work_files):
        if not path.endswith(".sql") or not guarded(path):
            continue
        old = git(repo, "show", f"{mb}:{path}") if path in base_files else None
        if old is None or not is_formatted(old):
            continue  # a new file, or not a changelog at the base
        if path not in work_files:
            failures.append(f"{path}: an applied changelog was deleted or moved (its changesets would run again)")
            continue
        with open(os.path.join(repo, path), encoding="utf-8", errors="replace") as fh:
            new = fh.read()
        old_sets, old_order = changesets(old)
        new_sets, _ = changesets(new)
        for cid in old_order:
            if cid not in new_sets:
                failures.append(f"{path}: changeset {cid} was applied and is gone")
                continue
            valid, run_on_change, body = new_sets[cid]
            if run_on_change and old_sets[cid][1]:
                continue  # runOnChange:true then and now: Liquibase runs the new text again, by design
            if body != old_sets[cid][2] and not valid:
                failures.append(f"{path}: changeset {cid} was applied and its text changed"
                                " (add a new changeset, or a --validCheckSum: line in its header)")

    for f in failures:
        print(f)
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())

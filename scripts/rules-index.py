#!/usr/bin/env python3
"""Print RULES.md: every badged rule in skills/elioo-java-style/guide/*.md, one line each, by section.

Usage: python3 scripts/rules-index.py > skills/elioo-java-style/RULES.md
check-skill.sh compares the file with this output, so the index cannot drift from the guide
(accepted: P25).
"""
import glob
import os
import re
import sys

guide = sys.argv[1] if len(sys.argv) > 1 else os.path.join(
    os.path.dirname(__file__), "..", "skills", "elioo-java-style", "guide")
out = ["# Rules index",
       "",
       "Every rule in the guide, one line each, under its section and file. Read this first; open a",
       "section file only for the how and the examples. Generated from `guide/*.md` by",
       "`scripts/rules-index.py`; `check-skill.sh` fails when it differs. Badges: **Enforced** (a build",
       "check in the source repos), **Enforced (kit)** (a check the kit ships), **Convention** (review).",
       ""]
for path in sorted(glob.glob(os.path.join(guide, "[0-9][0-9]-*.md"))):
    text = open(path, encoding="utf-8").read()
    heading = re.search(r"^## (\d+)\. (.+)$", text, re.M)
    rules = re.search(r"^### Rules\n(.*?)(?=^### |^## |\Z)", text, re.M | re.S)
    if not heading or not rules:
        continue
    lines = [l for l in rules.group(1).splitlines() if l.startswith("- **")]
    if not lines:
        continue
    out.append(f"## §{heading.group(1)} {heading.group(2)} (`guide/{os.path.basename(path)}`)")
    out.append("")
    out.extend(lines)
    out.append("")
sys.stdout.write("\n".join(out).rstrip("\n") + "\n")

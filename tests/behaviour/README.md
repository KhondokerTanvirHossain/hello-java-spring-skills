# Behaviour tests

The content check (`scripts/check-skill.sh`) proves the files are complete. These tests prove
the skill *behaves*: a fresh agent with no conversation context gets the skill and one task,
and its output is compared with the guide.

How a run works:

1. `tests/fixtures/<name>/` is copied to `tests/tmp/<run>/repo/`, and
   `skills/elioo-java-style/` to `tests/tmp/<run>/skill/` (so a proposal lands in the copy's
   `decisions.md`, never the real one). `tests/tmp/` is git-ignored.
2. A fresh `general-purpose` agent is told: read and follow `skill/SKILL.md`, work in `repo/`,
   and the scenario prompt. Nothing else.
3. Its changes (`diff -ru`) and reply are scored against the pass criteria in
   `scenarios.md`, written before any run. Results go in `results-<date>.md`.
4. A failed criterion is fixed in SKILL.md or GUIDE.md wording, and only that scenario is rerun.

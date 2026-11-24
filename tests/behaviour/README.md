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
3. Its changes (`diff -ru`) and reply are scored against the pass criteria, written before any
   run. Results go in `results-<date>.md`.
4. A failed criterion is fixed in SKILL.md or guide wording.

## Two sets, three runs, a separate grader (accepted: P26)

A scenario that failed, was fixed for, and then passed proves the skill passes that scenario,
not that it works. So:

- **Tuning set** (`scenarios.md`): the scenarios the skill may be changed against. A failure
  here is fixed in wording and that scenario is rerun.
- **Held-out set** (`held-out.md`): written before any run and **never read while the skill
  is being changed**. It is run only to measure a finished round. When a held-out scenario
  fails, the failure is reported, the scenario moves to the tuning set, and a new held-out
  scenario replaces it, written before that round's next run.
- **Three runs** per scenario, each by a fresh agent, because one pass can be luck. A
  criterion passes only if it passes in all three; the result lists each run.
- **A separate grader**: each run is graded by another fresh agent that gets only the
  criteria, the run's diff and the run's reply, never the author's view of it. The author
  may dispute a grade in the results file, with the evidence, but does not overwrite it.

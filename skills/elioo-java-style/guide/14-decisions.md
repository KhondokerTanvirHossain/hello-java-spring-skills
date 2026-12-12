## 14. Decisions

`decisions.md`, next to `SKILL.md` (`../decisions.md` from this file), records every proposed
improvement and Tanvir's verdict: each `P<n>` entry carries its `Status:` line (accepted, rejected or
proposed), so read the status there, not from a list here. Its "Team review
2026-11-21" table lists D1–D20, and "Fixed defects" lists what was fixed at once under D20.

- The guide holds only what Tanvir has accepted. A rule that came from a proposal says
  `(accepted: P<n>)`.
- Something better than the guide is **proposed, never applied**: a new entry in
  `decisions.md` with status `proposed`, evidence, change, cost and a lean, and a line in the
  reply.
- Code the task touches is brought in line with the guide; a violation outside the task is
  reported, not fixed; a review reports and fixes only when asked.
- A **rejected** proposal is never proposed again. Before proposing, read `decisions.md`.
- When a proposal is accepted, the section it names changes in the same commit and the entry
  records the date.
- A confirmed defect in what the skill provides (a kit file, a template, a guide sample that
  breaks the guide's own rule) is not a proposal: it is fixed at once with a test that fails on
  it first, and logged under "Fixed defects". (decided: D20)

# Second review verdicts: build plan (2026-11-24)

Verdicts recorded by Tanvir on https://claude.ai/artifact/NzJf1nTon11ezecFr2QzbC (collection
`decisions`), read back 2026-11-24.

| Id | Verdict | Note from Tanvir |
|---|---|---|
| P19 | rejected | |
| P20 | accepted | Where does the check run (gateway or service)? What about public APIs such as registration? |
| P21 | accepted, with the OwnedEntity refinement | |
| P22 | accepted | Asked what an "Architecture Violation" is (answer: an ArchUnit test, it fails the build) |
| P23 | rejected | |
| P24 | rejected, superseded | "Developers must see everything except PII. No exception can be cut. If that means an error prints PII, then be it, but I can't lose important error info." |
| P25 | accepted | |
| P26 | accepted | |
| P27 | accepted | |
| P28 | rejected | |
| P29 | accepted: ban; ids stay on the wall clock | |
| P30 | accepted: Convention only | "Everything has an opaque id; we make sure of it. No hashing." |
| P31 | rejected | "Don't need over-engineering. Audit columns can be there." |
| Build | now, on this branch | |
| Branch | push and open a PR | |

## Rulings

- P24 note amends D17 (2026-11-24): stack traces keep their exception messages; the
  message-free converter goes. Our own log lines stay PII-free (ids only, PiiMasker), and P17
  stays: it already shows everything except the value (constraint name + ids).
- P20 public APIs: a `public` role segment (`/api/v1/<service>/public/<resource>`) is permitAll;
  the check runs in the service's Spring Security filter chain, before any controller.

## Tasks

1. Record verdicts in decisions.md (statuses, D17 amendment).
2. D17 amendment: remove MessageFreeThrowableConverter; test that stack traces keep messages.
3. P29: extend `no_clock_free_now`; fixture.
4. P22: `domain_restore_only_from_persistence`, `domain_fields_are_final`; fixtures.
5. P20: roles property, `public` segment, deny by default; route-role kit test; 403 test; fixture.
6. P21: `OwnedEntity`, owner-scoped base methods, ArchUnit ban, criteria allow-list; fixture.
7. P30 + P27 text.
8. P25: guide split + RULES.md; SKILL.md and check-skill follow.
9. P26: behaviour protocol, held-out set, access-control scenario; 3 runs, separate grader.
10. Verify all; push `main` (root commit) and the branch; open the PR.

## Progress
- T1+T2 done: 9670949
- T3+T4 done: 37d4b59
- T5 done: aa68b70
- T6 done: 4c54e43
- T7 done: 368db3b
- T8 done: a6f6a51
- T9 done: ef1f8c3; verify: check-skill 7/7, kit-only, full, 18/18 violations, --up ok; functional 3/4 (JwtValidation flake once)

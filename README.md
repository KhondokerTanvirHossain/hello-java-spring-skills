# hello-java-spring-skills

Tanvir's Java Spring skills: Claude Code skills that make Claude write Java and Spring Boot
code the way Tanvir does, and change that way only through proposals he accepts.

## Skills

| Skill | Path | What it does |
|---|---|---|
| `elioo-java-style` | [skills/elioo-java-style/](skills/elioo-java-style/) | Writes, changes and reviews Java / Spring Boot (WebFlux, R2DBC, hexagonal) code by one complete guide; anything beyond the guide is proposed, never applied. |

## Layout

```
hello-java-spring-skills/
├── README.md
├── scripts/check-skill.sh             content check: the test suite for the skill's files
├── skills/
│   └── elioo-java-style/
│       ├── SKILL.md                   what Claude loads: first steps, the four jobs, the proposal protocol
│       ├── RULES.md                   every rule, one line each (generated)
│       ├── guide/                     the guide, one file per section, §0–§14
│       ├── decisions.md               every proposal and verdict (P1–P17)
│       ├── templates/                 one file per kind of file the skill writes ({{placeholders}})
│       └── kit/                       files a new project copies on day one
├── tests/
│   ├── behaviour/                     scenarios, pass criteria and results of fresh-agent runs
│   └── fixtures/                      the small repos those runs work in
└── docs/
    ├── page/house-java-style.html     source of the visual page
    └── superpowers/                   the design (specs/) and the build plan (plans/)
```

## Activate a skill

```bash
ln -s "$PWD/skills/elioo-java-style" ~/.claude/skills/elioo-java-style
```

Claude Code then loads it when a task involves Java or Spring Boot code.

## Check the content

```bash
bash scripts/check-skill.sh all          # or one part: names | decisions | guide | templates | kit | skill | hygiene
```

It checks the guide's fixed headings, the required phrases and badged rules per section,
the decisions log, that templates and kit exist and do not log `e.getMessage()` or header
values or call `findById`/`findAll`, and that no employer platform name appears anywhere.

Behaviour is tested separately: see [tests/behaviour/README.md](tests/behaviour/README.md).

## Read more

- The guide: [skills/elioo-java-style/RULES.md](skills/elioo-java-style/RULES.md), then [skills/elioo-java-style/guide/](skills/elioo-java-style/guide/)
- Proposals and verdicts: [skills/elioo-java-style/decisions.md](skills/elioo-java-style/decisions.md)
- Visual page: https://claude.ai/artifact/9KxgLNvEkKF6bm1VpbY1q4
- Design: [docs/superpowers/specs/2026-11-18-elioo-java-style-design.md](docs/superpowers/specs/2026-11-18-elioo-java-style-design.md)
- Plan: [docs/superpowers/plans/2026-11-18-elioo-java-style.md](docs/superpowers/plans/2026-11-18-elioo-java-style.md)

## Prove the kit and templates

```bash
bash scripts/build-sample.sh                  # kit + one slice: unit, ArchUnit, integration (Testcontainers), coverage, Checkstyle, Spotless
bash scripts/build-sample.sh --kit-only       # a new project on day one
bash scripts/build-sample.sh --functional     # the slice in router + handler style
bash scripts/build-sample.sh --violation <r>  # one deliberate violation; passes only if the build fails on that rule
bash scripts/build-sample.sh --up             # image, compose stack, real token, create and list, logs on the volume
```

Inputs live in [tests/sample/](tests/sample/); the rendered project goes to `build/sample/`.
Needs Java 21, Docker and a Gradle 9 distribution in `~/.gradle/wrapper/dists` (used once, to
make the wrapper).

## Status

- Guide, skill, decisions, templates and kit follow the team's decisions of 2026-11-21 (D1–D20,
  [the record](docs/superpowers/specs/2026-11-21-team-review-decisions.md)).
- Kit and templates are compiled, tested and run by `scripts/build-sample.sh` on Spring Boot
  4.1.3, Gradle 9.9.2 and Java 21; every Enforced rule added in the review has a violation
  fixture that fails the build.
- `SafeRepository<E>` is still to be built, in `elioo-java-template`.

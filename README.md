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
│       ├── GUIDE.md                   the complete guide, §0–§14
│       ├── decisions.md               every proposal and verdict (P1–P17)
│       ├── templates/                 one file per kind of file the skill writes ({{placeholders}})
│       └── kit/                       files a new project copies on day one (unverified until elioo-java-template)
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

- The guide: [skills/elioo-java-style/GUIDE.md](skills/elioo-java-style/GUIDE.md)
- Proposals and verdicts: [skills/elioo-java-style/decisions.md](skills/elioo-java-style/decisions.md)
- Visual page: https://claude.ai/artifact/9KxgLNvEkKF6bm1VpbY1q4
- Design: [docs/superpowers/specs/2026-11-18-elioo-java-style-design.md](docs/superpowers/specs/2026-11-18-elioo-java-style-design.md)
- Plan: [docs/superpowers/plans/2026-11-18-elioo-java-style.md](docs/superpowers/plans/2026-11-18-elioo-java-style.md)

## Status

- Guide, skill, decisions, templates and kit: written and content-checked; five behaviour
  scenarios pass.
- Templates and kit are **not compiled**. The next project, `elioo-java-template`, applies the
  kit, fills the templates, builds them and proves each Enforced rule fails on a violation;
  `SafeRepository<E>` is built there too.

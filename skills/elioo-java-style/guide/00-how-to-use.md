# The elioo Java style guide

How Tanvir writes Java and Spring Boot services: the module setup, the hexagonal layout down
to which file holds which code, logging, errors, persistence, tests, build and ship.

The guide is one file per section in `guide/` (accepted: P25), each complete on its own and
ending with `### Rules`. A section points to another only as `§<n>`; `§7` is
`guide/07-logging.md`. Every rule of every section, one line each, is in `RULES.md` beside
`SKILL.md`: read that first, then only the section files the job needs.

## 0. How to use this guide

### What counts as the style

When the sources this guide was written from disagree, the higher row wins. Anything that is
in none of them is not a rule yet: ask, or propose it (§14), never invent it.

| Rank | Source | What it decides |
|---|---|---|
| 1 | the reference service (its architecture rulebook, `.claude/rules`, ArchitectureTest, Checkstyle) | Slice layout, naming, the one contract (`ApiResponse`, `ErrorCode`, `AppException`), persistence, Liquibase, `PiiMasker`, log levels, test style, build gates |
| 2 | pin-service, program-management | Only what rank 1 does not cover: the request/response web filter, MDC propagation, WireMock for outbound HTTP, the logback appenders |
| 3 | elioo-health library modules | How a shared library module is built: real auto-configuration, properties, `java-library` + `maven-publish` |
| 4 | sms-alert-v2 | Only the layout idea: `shared/` split by concern, `services/` for deployables |

Retired from older code, never written again: a base router and base handler, an
exception-handler utility taking `(HttpStatus, message)`, a Gson `toString` with a masking
annotation, logging whole objects at INFO, and `onErrorResume` for compensation. Their
replacements are `@RestController` (§6), `AppException(ErrorCode)` (§8), `PiiMasker` and the
levels table (§7), and `Mono.usingWhen` (§8).

### Naming for new code

New code is elioo code: packages `com.elioo.<service>` (shared modules
`com.elioo.shared.<module>`), Gradle group `com.elioo`, properties `elioo.*`, domain
`eliooo.org`, CI on GitHub Actions, images on GHCR, libraries on GitHub Packages. Platform
specifics are written generically: "the identity the edge injects", "wherever the system
guards routes".

### The repo you are in comes first

- The repo's **written** rules win: its `CLAUDE.md`, `.claude/rules`, and build
  configuration. The guide fills everything they do not cover.
- Whatever the repo already does structurally also wins: its package root (an existing
  `com.acme.x` stays `com.acme.x`), single or multi-module shape, `@RestController` or router
  + handler, Liquibase or Flyway. A Flyway repo gets Flyway migrations, never Liquibase files.
- Unwritten habits in surrounding code are not rules. Where the repo is silent and the code
  around you disagrees with the guide, follow the guide in the code you write and report the
  difference.

### Badges

Every rule in a `### Rules` list carries one badge:

- **Enforced**: a build check fails when the rule is broken (Checkstyle, ArchUnit, Spotless,
  JaCoCo, a test) in the source repos today.
- **Enforced (kit)**: enforced by a check or test that ships in this skill's `kit/`, proven by
  `scripts/build-sample.sh` (and, for a rule, by a violation fixture that fails the build). In a
  project that has not copied that kit file it is a Convention.
- **Convention**: checked in review, not by the build. A rule whose only guard is a test the
  developer must remember to write is a Convention, however important it is.

A rule that came from an accepted proposal ends with `(accepted: P<n>)`; `decisions.md`
has the evidence and the date.

### Where the examples live

The samples use one service, `health-record` (package `com.elioo.healthrecord`), and one
slice, `vitalsign` (a patient records a blood pressure or a pulse). `templates/` holds the
same files with placeholders (`{{root}}`, `{{Feature}}`, `{{feature}}`, …; see
`templates/README.md`). `kit/` holds the files a new project copies on day one. Both are
proven: `scripts/build-sample.sh` in the skill's repo renders them into a sample service and
runs the full build, a compose smoke test, and one deliberate violation per Enforced rule.

Rules decided by the team on 2026-11-21 say `(decided: D<n>)`; see `decisions.md`, "Team
review 2026-11-21".

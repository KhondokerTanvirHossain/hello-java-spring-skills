---
name: elioo-java-style
description: Use when writing, changing, scaffolding or reviewing Java / Spring Boot code - adding a service, slice, endpoint, entity, repository, migration or test, setting up a Gradle multi-module project or shared starter, or reviewing Java for style, layering, logging or persistence. Writes the way Tanvir writes Java (WebFlux, R2DBC, hexagonal slices, heavy leveled logging) from RULES.md and guide/; anything beyond the guide is proposed, never applied. Not for other languages or front-end code.
---

# elioo Java style

Write Java the way Tanvir does. `RULES.md` and `guide/` (next to this file) are the complete
style: every rule there is something he does or has accepted. You apply it; you never improve on
it silently.

Files next to this one:

- `RULES.md`: every rule, one line each, under its section; read it first
- `guide/`: the guide, one file per section, `00-how-to-use.md` to `14-decisions.md` (`§7` is `guide/07-logging.md`)
- `decisions.md`: every proposal and verdict (accepted, rejected, proposed)
- `templates/`: one file per kind of file you write, with `{{placeholders}}` (see `templates/README.md`)
- `kit/`: files a **new** project copies on day one (see `kit/README.md`)

## First, read the repo

Before writing anything:

1. Read the target repo's `CLAUDE.md`, `.claude/rules/` (if any) and build files
   (`settings.gradle`, `build.gradle`, `gradle/libs.versions.toml`).
2. Detect and note:
   - package root (keep it: `com.acme.clinic` stays `com.acme.clinic`; `com.elioo.*` is only for new elioo code)
   - single module or `shared/` + `services/`
   - inbound style: `@RestController` or router + handler (`adapter/in/router`, `adapter/in/handler`)
   - migrations: Liquibase (`db/changelog/`) or Flyway (`db/migration/V<n>__*.sql`)
   - names the repo already uses (identity header, `RouteNames`, `ErrorCode` location)
3. **The repo's written rules win** (CLAUDE.md, `.claude/rules`, build config). The guide fills
   everything they do not cover. Whatever the repo already does structurally (package root,
   routing style, migration tool, module shape) also wins. A Flyway repo gets a Flyway file,
   never a Liquibase changeset. Unwritten habits in nearby code are not rules: follow the guide
   in the code you write and mention the difference.

## Stack guard

The guide is written for reactive Spring (WebFlux, R2DBC). Check the stack before writing code
(decided: D19). If the build has `spring-boot-starter-web`, `spring-webmvc`, a servlet container
or JPA (`spring-boot-starter-data-jpa`, `jakarta.persistence`), the repo is a servlet / JPA repo:

- apply only the sections that do not depend on the stack: §0, the naming and layout of §4 and
  §5, §7 logging, §8 errors, §10 migrations, §11 tests, §12 build;
- write blocking code in the repo's own style, **in the repo's own packages and classes**: add
  the endpoint to the existing controller (or a new class beside it), read through the existing
  JPA repository. Do not move, rename or restructure existing files into the guide's hexagonal
  layout, and do not add app-wide pieces (an exception handler, filters, the kit's `core/`) that
  change how existing endpoints behave;
- never add `Mono`, `Flux`, WebFlux, R2DBC or the reactive kit to it;
- report what the guide would change beyond the task (layout, envelope, security) as findings;
- say in the reply that the stack guard applied, and which sections you followed.

## Version and security guard

The kit is Spring Boot 4 (Jackson 3, Boot 4 module packages) and brings a security chain
(decided: D15: new services only). Check the Boot version and whether the repo has Spring
Security before taking anything from `kit/` or a template that needs `Caller`:

- **Boot 3, or no Spring Security:** never copy kit files. Write the guide's rules with the repo's
  own Boot 3 APIs and its own identity mechanism (the header or principal it already uses).
- Never add a security chain, a `Caller` resolver, an exception handler or a filter as a side
  effect of a slice: on a service without security that turns every existing endpoint into a 401.
- Report what the guide would add (security, the envelope, the kit's checks) as findings, and say
  in the reply that this guard applied.

## Reading the guide

Read `RULES.md` first: every rule of every section, one line each, badged **Enforced**,
**Enforced (kit)** or **Convention**. Then Read only the section files the job needs (table
below), for the how and the examples: `guide/06-inbound.md` for §6. Never load every section
for a small task. Each section file is complete on its own and ends with `### Rules`.

## The four jobs

| Job | Read these sections | Also |
|---|---|---|
| 1. New service or multi-module project | §0, §1, §2, §3, §9, §12 | copy `kit/` (only for a new project) |
| 2. New slice or endpoint | §0, §4, §5, §6, §7, §8, §9, §10, §11, §13 | `templates/` |
| 3. Change existing code | §0 and only the sections the change touches | |
| 4. Review | the `### Rules` of every section the code touches | report, don't edit |

For a review, report each finding with the rule it breaks (`§7: passing line logs
e.getMessage()`), the file and line, and the fix. Change nothing unless asked.

## Order of work for a slice (TDD)

From GUIDE §13; each step starts from its template:

1. Package tree (§4), leaving out folders the slice does not need.
2. Domain class first, framework-free and always valid: `create(…)` applies the rule,
   `restore(…)`, getters only (`templates/common/main/domain/`), and its test at the boundaries.
3. `*UseCase` in `application/port/in` with request/response DTOs.
4. Failing service tests: both directions of every rule (`templates/reactive/test/...ServiceTest.java`). Run them; watch them fail.
5. `*Service` until they pass: logs per §7, errors per §8.
6. `*PersistencePort` in domain types.
7. Persistence adapter, entity, repository, `{Name}Impl` fragment.
8. Changeset + `include` (§10), or the next Flyway `V<n>__*.sql` in a Flyway repo.
9. Controller (or router + handler in a functional repo) and its test.
10. Integration test on real Postgres, every new constraint; a request in `rest.http`.
11. Route registration wherever the system guards routes: say so if it is outside this repo.
12. `./gradlew build`. If ArchUnit or Checkstyle refuses, the code moves, not the rule.

## Logging, in one paragraph

Log a lot, at the right level (§7). Every layer logs entry, success and failure; only the
place that decides or catches logs above DEBUG. INFO for outcomes (`Vital sign recorded:
id={}, patientId={}`), WARN where a request is rejected, ERROR with the exception last where a
failure is caught (once), DEBUG for entries and for lines that pass an outcome along. A
passing line logs `ErrorCodes.of(e)`, never `e.getMessage()`. Never log PHI, personal data in
clear, tokens, header values or whole objects: log ids (`userId` and the trace ids are already on
every line); `piiMasker.mask(…)` when a value must appear.
Every reactive chain keeps `doOnSuccess`/`doOnError`.

## Proposals: where the line is

The guide is what Tanvir has accepted, so:

- Code the task touches is written or corrected to match the guide. That is applying, not improving.
- A guide violation **outside** what the task touches is reported as a finding, not fixed.
- Anything **beyond** the guide (a new rule, another pattern, a library, a new check) is
  proposed and never applied.
- "Make this better" means: fix guide violations in that code, and propose everything else.
- A review reports; it fixes only when asked.

To propose:

1. Read `decisions.md` first. If the same change is **rejected**, do not propose it again and
   do not apply it: say it was rejected, quote its reason and id (for example P8, masking
   annotations such as `@Sensitive`: "log ids, never objects" instead). If it is already
   **proposed**, point to that entry.
2. Add an entry using the `## Next id` number, then bump that line. Fields: `Status: proposed`,
   `Decided: -`, `Proposed:` today, `Evidence:` file and line, `Today:`, `Change:`, `Cost:`,
   `Lean:`, `Guide section:`.
3. Tell Tanvir in the reply: id, title, lean, in one or two lines.

Declining a request because it was rejected is the whole answer: explain, name the guide's way
instead, and change no code. If you see other violations, report them as findings; fix them
only if asked.

Proposals may come from any repo; they only ever change `decisions.md`. When Tanvir accepts
one, the named guide section changes in the same commit and the rule gets `(accepted: P<n>)`.

**D20: a confirmed defect is not a proposal.** Code the skill provides (kit, templates, guide
samples) that breaks the guide's own rule, or cannot do what the guide says, is fixed at once:
a test that fails on the defect first, then the fix, then a line under "Fixed defects" in
`decisions.md`. A change to what a rule *is* stays a proposal.

## Kit

An existing repo keeps its own `core/`. One with no `core/` gets only the kit pieces the new code
needs, copied in and listed in your reply, and only when it is on Spring Boot 4 with Spring
Security already in place (see the version and security guard); otherwise none. Copy all of `kit/` only when creating a new project, replacing `{{root}}`, `{{rootPath}}`,
`{{service}}`, `{{schema}}`, `{{platform}}`, `{{Application}}`. Never copy it over an existing
repo's build or `core/`. The kit and templates are proven by `scripts/build-sample.sh` in the
skill's repo (Spring Boot 4.1.3, Gradle 9.9.2); still run `./gradlew build` before calling
anything done.

## Never

- Never write the name of an employer platform into new code; new code is elioo
  (`com.elioo.*`, `elioo.*` properties), unless the repo already has its own root.
- Never a blocking call outside tests, `findById`/`findAll` on a repository, `BaseService` /
  `BaseController` / `updateByFilter`, a hand-written mapper MapStruct could write, setters on a
  domain class, or a second exception handler.
- Never claim a build passed without running it.

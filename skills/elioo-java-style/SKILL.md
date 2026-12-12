---
name: elioo-java-style
description: Use when writing, changing, scaffolding or reviewing Java / Spring Boot code - adding a service, slice, endpoint, entity, repository, migration or test, setting up a Gradle multi-module project or shared starter, publishing events to Kafka or keeping a copy of another service's data, analytics reports across services (CDC), an audit trail ("who changed" a record), multi-tenancy (tenants in schemas of their own), or reviewing Java for style, layering, logging or persistence, or setting up the flags server (ff4j console) or the API gateway for a platform. Writes the way Tanvir writes Java on one of two stacks, reactive (WebFlux, R2DBC) or servlet (Spring MVC on virtual threads, Spring Data JDBC), with hexagonal slices and heavy leveled logging, from RULES.md and guide/; a new service asks which stack first; anything beyond the guide is proposed, never applied. Also for setting up auth: a Keycloak realm (overlay, conformance) or Firebase auth. Not for other languages or front-end code.
---

# elioo Java style

Write Java the way Tanvir does. `RULES.md` and `guide/` (next to this file) are the complete style:
every rule there is something he does or has accepted. You apply it; you never improve on it
silently. Two stacks, **reactive** and **servlet**, and one stack per repository: settle it first.

Files next to this one:
- `RULES.md`: every rule, one line each, under its section; read it first
- `guide/`: the guide, one file per section, `00-how-to-use.md` to `19-analytics.md` (`§7` is `guide/07-logging.md`)
- `decisions.md`: every proposal and verdict (accepted, rejected, proposed)
- `templates/`: one file per kind of file you write, with `{{placeholders}}`, in `common/` plus `reactive/` or `servlet/` (see `templates/README.md`)
- `kit/`: files a **new** project copies on day one, split the same way (see `kit/README.md`)
- `platform/`: what runs beside the services, or is copied whole: the flags server (`platform/flags-server/`, §15; copy it whole when asked to set up the flags server or ff4j console, see its README), Kafka (`platform/kafka/`, §16), the audit service (`platform/audit/`, §17), the tenant registry (`platform/tenant-registry/`, §18), analytics through CDC (`platform/analytics/`, §19: connector renderer, SMTs, the analytics database, alerts, runbook), the gateway (`platform/gateway/`: the one door: routes, token check, BFF sign-in, limits, breakers, trace start; guide §6 "Behind the gateway"; when asked to set up the gateway, API gateway or BFF sign-in), auth on a Keycloak realm (`platform/keycloak/`) or Firebase (`platform/firebase/`)

## First, read the repo

1. Read the target repo's root `CLAUDE.md`, `.claude/rules/` (if any) and build files
   (`settings.gradle`, `build.gradle`, `gradle/libs.versions.toml`).
2. **Settle the stack** (next section). For a new service with no `elioo stack:` line, that means asking the user and
   waiting for the answer: no file is written, copied or generated before it.
3. Note the package root (keep it: `com.acme.clinic` stays `com.acme.clinic`; `com.elioo.*` is only
   for new elioo code), single module or `shared/` + `services/`, the inbound style
   (`@RestController`, or on reactive a router + handler in `adapter/in/router`, `adapter/in/handler`),
   the migration tool (Liquibase `db/changelog/` or Flyway `db/migration/V<n>__*.sql`) and the names
   the repo already uses (identity header, `RouteNames`, `ErrorCode` location).
4. **The repo's written rules win** (CLAUDE.md, `.claude/rules`, build config); the guide fills
   everything they do not cover. Whatever the repo already does structurally (package root, routing
   style, migration tool, module shape) also wins: a Flyway repo gets a Flyway file, never a
   Liquibase changeset. Unwritten habits in nearby code are not rules: follow the guide in the code
   you write and mention the difference.

## Choose the stack

**One stack per repository** (accepted: P35): a single service or a whole multi-module platform,
recorded on its own line in the root `CLAUDE.md`: `elioo stack: reactive` or `elioo stack: servlet`.
Its shared starters are for that stack only; a service added to it reads the line and never asks
again. Mixing stacks in one repository is not supported; wanting it is a proposal.

**A new service or project** (an empty repo, or no `elioo stack:` line and no build to detect from):
your first reply asks this question and does nothing else. Never pick silently, never default to
reactive, never scaffold first and ask later.

> Which stack should this service use?
> - **reactive**: Spring WebFlux, R2DBC, `WebClient`; every layer returns `Mono`/`Flux`. Lowest memory with thousands of slow calls in flight.
> - **servlet**: Spring MVC on virtual threads, Spring Data JDBC + `JdbcClient`, `RestClient`; plain blocking code. As fast or faster on database reads in the benchmark.
> - Evidence: `<skill repo>/docs/evidence/2026-11-30-reactive-vs-virtual-threads/README.md`

Give the evidence path absolute: `<skill repo>` is two folders above this file's real path
(`realpath` on `SKILL.md`; the skill is usually a symlink). Only a stack the request names outright is
an answer ("reactive", "WebFlux", "servlet", "MVC on virtual threads"); say which one you took. A
library in the request is not. With the answer, first write the line `elioo stack: <stack>` in the
root `CLAUDE.md` (create it if missing), before any other file; then copy `kit/common/` and `kit/<stack>/` by `kit/README.md` "What goes where".

**An existing repo** is detected from its build; the first row that matches wins:

| The build has | Apply |
|---|---|
| a root `CLAUDE.md` line `elioo stack: …` | that stack |
| WebFlux (`spring-boot-starter-webflux`) and R2DBC, without MVC, JDBC data access or JPA | reactive |
| Spring MVC (`spring-boot-starter-webmvc`/`-web`, `spring-webmvc`) and Spring Data JDBC or plain JDBC, without WebFlux, R2DBC or JPA | servlet |
| JPA (`spring-boot-starter-data-jpa`, `jakarta.persistence`) on either web stack | the stack guard |
| anything else: WebFlux and MVC together, R2DBC and JDBC data access together, or no row above | the stack guard |

The JDBC driver Liquibase runs over is not JDBC data access. Boot 3, or no Spring Security: the
version and security guard applies too, whatever the row. Detection does not edit `CLAUDE.md`;
say in the reply which stack you applied and why.
**Every reply that changes code in a reactive or servlet repo opens with one line:** `Stack: <stack> — [<stack>] rules relied on: <rule>, <rule>`
(list only rules you actually applied; e.g. `Stack: servlet — [servlet] rules relied on: pool settings left at the kit's explicit values`).

## Stack guard

The two stacks never mix: never add `Mono`, `Flux`, WebFlux, R2DBC or the reactive kit to a servlet
repo, and never add blocking JDBC or `RestClient` calls to a reactive repo. A repo with JPA, a mixed
build, or one no row matches is on neither stack (decided: D19):
- apply only the sections that do not depend on the stack (§0, the naming and layout of §4 and §5,
  §7 logging, §8 errors, §10 migrations, §11 tests, §12 build): their shared parts and untagged rules only;
- write code in the style of the code it sits beside (blocking in an MVC + JPA repo), **in the
  repo's own packages and classes**: add the endpoint to the existing controller (or a new class
  beside it), read through the existing repository. Do not move, rename or restructure existing
  files into the guide's hexagonal layout, and do not add app-wide pieces (an exception handler,
  filters, the kit's `core/`) that change how existing endpoints behave;
- add no stack dependency or kit the build does not already have;
- report what the guide would change beyond the task (layout, envelope, security) as findings;
- say in the reply that the stack guard applied, naming the build that triggered it
  (e.g. "Spring MVC + JPA", "WebFlux + MVC"), and list the sections you followed **by number**
  (e.g. "§0, §4, §5, §7, §8, §10, §11, §12"), never only "the stack-independent sections".

## Version and security guard

The kit is Spring Boot 4 (Jackson 3, Boot 4 module packages) and brings a security chain (decided:
D15: new services only). Check the Boot version and whether the repo has Spring Security before
taking anything from `kit/` or a template that needs `Caller`:
- **Boot 3, or no Spring Security:** never copy kit files. Write the guide's rules with the repo's
  own Boot 3 APIs and its own identity mechanism (the header or principal it already uses).
- Never add a security chain, a `Caller` resolver, an exception handler or a filter as a side
  effect of a slice: on a service without security that turns every existing endpoint into a 401.
- Report what the guide would add (security, the envelope, the kit's checks) as findings; say this guard applied.

## Reading the guide

Read `RULES.md` first: every rule of every section, one line each, badged **Enforced**, **Enforced (kit)** or
**Convention**; a rule for one stack only is tagged after its badge, `[reactive]` or `[servlet]` (`[tenancy]` when it holds only with tenancy), and an untagged rule applies to both. Follow the untagged rules and your stack's,
never the other's. Then Read only the section files the job needs (table below), for the how and
the examples: `guide/06-inbound.md` for §6. Never load every section for a small task. Each section
file is complete on its own and ends with `### Rules`. §2, §5, §6, §7, §8, §9, §11, §13, §15, §16, §17 and §18 have a
shared part, then `### Reactive` and `### Servlet`: read the shared part and your stack's one only.

## The four jobs

| Job | Read these sections | Also |
|---|---|---|
| 1. New service or multi-module project | the stack question first; then §0, §1, §2, §3, §9, §12 | copy `kit/common/` + `kit/<stack>/` by `kit/README.md` "What goes where" (only for a new project; `messaging/`, `tenancy/`, `analytics/` only for a service that needs that layer) |
| 2. New slice or endpoint | §0, §4, §5, §6, §7, §8, §9, §10, §11, §13 (shared part + your stack's subsection); §15 when the slice has a switch or an unreleased endpoint; §16 when the slice publishes or keeps a copy; §17 when the slice's entity is audited; §18 when the service serves tenants; §19 when the service publishes to analytics, or is the analytics service (`--analytics-service` template kind) | `templates/common/` + `templates/<stack>/`; the create endpoint takes `IdempotencyKey` |
| 3. Change existing code | §0 and only the sections the change touches | |
| 4. Review | the `### Rules` of every section the code touches (untagged + your stack's) | report each finding with the rule it breaks (`§7: passing line logs e.getMessage()`), the file and line, and the fix; change nothing unless asked |

## Order of work for a slice (TDD)

**No owner slice?** In a new service with no other slices yet (a fresh kit service), and nothing in the repo or request naming the owner's home, do not stop
to ask: first add a minimal read-only one (its table with a unique `identity` column, `findByIdentity`, `<OWNER>_NOT_FOUND`, no registration
endpoint) and report it as a decision for the user. In a repo that has slices, ask where the owner lives, unless the repo or request names its home:
then call it through an outbound port and say so. Then, from GUIDE §13 (each step starts from its template):
1. Package tree (§4), leaving out folders the slice does not need.
2. Domain class first, framework-free and always valid: `create(…)` applies the rule,
   `restore(…)`, getters only (`templates/common/main/domain/`), and its test at the boundaries.
3. `*UseCase` in `application/port/in` with request/response DTOs.
4. Failing service tests: both directions of every rule (`templates/<stack>/test/...ServiceTest.java`). Run them; watch them fail.
5. `*Service` until they pass: logs per §7, errors per §8.
6. `*PersistencePort` in domain types.
7. Persistence adapter, entity, repository (`*R2dbcRepository` or `*JdbcRepository`), `{Name}Impl` fragment.
8. Changeset + `include` (§10), or the next Flyway `V<n>__*.sql` in a Flyway repo.
9. Controller (or router + handler in a reactive functional repo) and its test.
10. Integration test on real Postgres, every new constraint; a request in `rest.http`.
11. Route registration wherever the system guards routes: say so if it is outside this repo.
12. `./gradlew build`. If ArchUnit or Checkstyle refuses, the code moves, not the rule.

## Logging, in one paragraph

Log a lot, at the right level (§7). Every layer logs entry, success and failure; only the place
that decides or catches logs above DEBUG. INFO for outcomes (`Vital sign recorded: id={},
patientId={}`), WARN where a request is rejected, ERROR with the exception last where a failure is
caught (once), DEBUG for entries and for lines that pass an outcome along. A passing line logs
`ErrorCodes.of(e)`, never `e.getMessage()`. Never log PHI, personal data in clear, tokens, header
values or whole objects: log ids (`userId` and the trace ids are already on every line);
`piiMasker.mask(…)` when a value must appear. Reactive: every chain keeps `doOnSuccess`/`doOnError`.
Servlet: work handed to another thread loses the MDC unless you copy it in, as the adapter template does.

## Proposals: where the line is

The guide is what Tanvir has accepted, so:
- Code the task touches is written or corrected to match the guide. That is applying, not improving.
- A guide violation **outside** what the task touches is reported as a finding, not fixed.
- Anything **beyond** the guide (a new rule, another pattern, a library, a new check) is proposed and never applied.
- "Make this better" means: fix guide violations in that code, and propose everything else. A review reports; it fixes only when asked.

To propose:
1. Read `decisions.md` first. If the same change is **rejected**, do not propose it again and do not
   apply it: say it was rejected, quote its reason and id (for example P8, masking annotations such
   as `@Sensitive`: "log ids, never objects" instead). If it is already **proposed**, point to it.
2. Add an entry using the `## Next id` number, then bump that line. Fields: `Status: proposed`,
   `Decided: -`, `Proposed:` today, `Evidence:` file and line, `Today:`, `Change:`, `Cost:`, `Lean:`, `Guide section:`.
3. Tell Tanvir in the reply: id, title, lean, in one or two lines.

Declining a request because it was rejected is the whole answer: explain, name the guide's way
instead, and change no code. If you see other violations, report them as findings; fix them only if
asked. Proposals may come from any repo; they only ever change `decisions.md`. When Tanvir accepts
one, the named guide section changes in the same commit and the rule gets `(accepted: P<n>)`.

**D20: a confirmed defect is not a proposal.** Code the skill provides (kit, templates, guide
samples) that breaks the guide's own rule, or cannot do what the guide says, is fixed at once: a
test that fails on the defect first, then the fix, then a line under "Fixed defects" in
`decisions.md`. A change to what a rule *is* stays a proposal.

## Kit

An existing repo keeps its own `core/`. One with no `core/` gets only the kit pieces the new code
needs (from `kit/common/` and its stack's folder), listed in your reply, and only on Spring Boot 4
with Spring Security in place (see the version and security guard); otherwise none. Copy `kit/common/` and `kit/<stack>/` only for a new project, each file to the path `kit/README.md` "What goes where" gives it
(the `messaging/`, `tenancy/` and `analytics/` folders only for a service that needs that layer), replacing `{{root}}`, `{{rootPath}}`,
`{{service}}`, `{{schema}}`, `{{platform}}`, `{{Application}}`, `{{date}}` and `{{role}}` (every role
segment the routes use, comma-separated); never over an existing build or `core/`. Both stacks are
proven by `scripts/build-sample.sh --stack reactive|servlet` in the skill's repo (Spring Boot 4.1.3,
Gradle 9.9.2, Java 25); still run `./gradlew build` before calling it done.

## Never (untagged lines hold on both stacks)

- Never write the name of an employer platform into new code; new code is elioo (`com.elioo.*`, `elioo.*` properties), unless the repo already has its own root.
- Never `findById`/`findAll` on a repository, `BaseService` / `BaseController` / `updateByFilter`, a hand-written mapper MapStruct could write, setters on a domain class, a second exception handler, or a pool or cache left at a library default.
- Never two stacks in one repository, and never a new service's stack picked silently.
- Never claim a build passed without running it.
- Never a flag read in `domain` or `application`, and never a flag as authorization, a contract change or a permanent business rule (§15).
- Never a data change sent to Kafka outside the outbox, a topic created by a service, or request/reply over Kafka (§16).
- `[reactive]` Never a blocking call outside tests (`.block()` and its kin, except `.block()` in an `adapter/in/messaging/*Listener`, §16, and `.block(Duration)` in an `adapter/in/schedule/*Job`, §19), and never blocking JDBC or `RestClient` calls in a reactive repo.
- `[servlet]` Never `Mono`, `Flux`, WebFlux, R2DBC or the reactive kit; never JPA, a functional router, or the JDK `HttpClient` as the
  HTTP engine; never an outbound client that leaves the kit's `RestClient.Builder` and its sized pool (`RestClientSsl`, `.requestFactory(…)`, `RestClient.create()`: §9).

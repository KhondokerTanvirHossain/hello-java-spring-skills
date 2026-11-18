# elioo Java style — skill and guide: design

Date: 2026-11-18 · Owner: Tanvir · Status: approved 2026-11-18

## 1. Intent

Tanvir wants Claude to write Java exactly the way he does, across every project, and to
get better only in ways he has accepted. Today his conventions live in his head, spread
across office repos that disagree with each other, and in one project (elioo-health)
written largely with Claude, which logs a third as much as he does. The result is code
that drifts from his style and has to be corrected by hand.

This work produces two things:

1. **One complete guide** (`GUIDE.md`) that says how he writes Java: module setup, the
   hexagonal layout down to which file holds which code, logging, errors, persistence,
   tests, build and ship. Detailed enough that nothing has to be guessed.
2. **A skill** (`elioo-java-style`) that makes Claude follow that guide when writing,
   changing or reviewing Java, and that turns every "this could be better" into a
   proposal he accepts or rejects instead of a silent change.

A visual companion page already exists and stays in sync with the guide:
https://claude.ai/artifact/9KxgLNvEkKF6bm1VpbY1q4 (source copy:
`docs/page/house-java-style.html` in this repo; it contains every code sample
agreed so far).

## 2. Goals, non-goals, anti-goals

**Goals**
- A reader (human or agent) can build a new service or a new slice from `GUIDE.md`
  alone, with every folder, file name, annotation, log line and test in his style.
- Every rule is labelled **Enforced** (a build check fails) or **Convention** (a
  review item), and points to a template or example that shows it.
- The skill reads only the sections a task needs, not the whole guide.
- Improvements reach the guide only through the proposal protocol (§7).
- New projects get the enforcement kit (ArchUnit, Checkstyle, Spotless, logback,
  version catalog) so "Enforced" is true on day one.

**Non-goals**
- No changes to any existing repo: not elioo-health (Medioo "runs in its own way"),
  not the office repos. They are sources only.
- No reference implementation yet. A compiling `elioo-java-template` project comes
  later, together with `SafeRepository` (§9). Until then templates are not compiled.
- No non-Spring Java, no front-end, no non-Java languages.
- `SafeRepository<E>` is not built here; the guide only names it as the target.

**Anti-goals** (failure even if it technically works)
- A long aspirational guide that describes a design the code does not have. The
  office rulebook replaced a 2,864-line generic one for exactly this reason. Every
  rule here must be something he actually does or has accepted.
- The word "niramoy" (or any employer platform name) anywhere in the skill, guide,
  templates, kit or page. Everything is elioo.
- The skill applying an improvement he has not accepted, or re-proposing one he
  rejected.
- The skill overriding a repo's own rules: a repo's `CLAUDE.md` and `.claude/rules`
  always win inside that repo.

## 3. Constraints

- **Naming:** packages `com.elioo.<service>` (shared modules `com.elioo.shared.<module>`),
  Gradle group `com.elioo`, properties `elioo.*`, domain `eliooo.org`, GitHub Actions,
  GHCR and GitHub Packages. Platform specifics from the office sources (Keycloak,
  `role_permission`, the gateway `username` header, GitLab) become generic wording:
  "the identity the edge injects", "wherever the system guards routes".
- **Stack the guide assumes:** Java 21, Spring Boot 3.4, WebFlux + R2DBC, PostgreSQL,
  Lombok, Liquibase, Testcontainers, JUnit 5, Mockito, StepVerifier, AssertJ, ArchUnit.
- **Migrations default: Liquibase** (decided). A repo that already uses Flyway keeps
  Flyway — the repo's own rules win.
- **Location:** Tanvir's skills repo `~/Documents/projects/github/hello-java-spring-skills`
  (git, branch `main`) — his "repo of Java Spring skills", meant to hold more skills
  later. The skill lives at `skills/elioo-java-style/`. Nothing is written in any other
  repo or in `~/.claude/skills`; making the skill active (e.g. a symlink from
  `~/.claude/skills/elioo-java-style`) is Tanvir's own step, described in the README.
- **Source authority** when sources disagree (decided):
  1. office `user-management` (its ARCHITECTURE_RULEBOOK, `.claude/rules`, ArchitectureTest)
  2. `pin-service`, `program-management` (helloperson) — only where 1 is silent:
     request/response filter, MDC propagation, WireMock, logback appenders
  3. `elioo-health` library modules — how a shared module is built
  4. `sms-alert-v2` — only the `shared/` + `services/` layout idea

  Source checkouts to read: `~/Documents/000_office/umr/gitlab/user-management`,
  `~/Documents/000_office/umr/gitlab/pin-service`,
  `~/Documents/000_office/pfh/gitlab_com/program-management` (helloperson). Read-only.

## 4. Approaches considered

| | Approach | Trade-off | |
|---|---|---|---|
| A | Everything in one big `SKILL.md` | Simplest; but 1,500+ lines load on every use, even a one-line change | rejected |
| **B** | **One complete `GUIDE.md` + short `SKILL.md` that reads only the needed sections, plus templates, kit and a decisions log** | One file to read for a human, one section for the agent; templates are not compiled until the reference project exists | **chosen** |
| C | B plus a compiling reference project | Strongest guarantee; a project in itself | deferred: built later with `SafeRepository` |

## 5. What gets built

```
hello-java-spring-skills/
├── README.md                       what the repo holds, how to activate a skill
├── skills/
│   └── elioo-java-style/
│       ├── SKILL.md                ~150 lines
│       ├── GUIDE.md                the complete guide (§6)
│       ├── decisions.md            proposal log (§7)
│       ├── templates/              one file per kind of file the skill writes (§8)
│       └── kit/                    files copied into new projects (§8)
└── docs/
    ├── superpowers/specs/          this design
    ├── superpowers/plans/          the build plan
    └── page/house-java-style.html  source of the visual page
```

### 5.1 SKILL.md

- **Frontmatter description** triggers on: writing, changing, scaffolding or reviewing
  Java / Spring Boot code; adding a service, slice, endpoint, entity, migration or test;
  setting up a Gradle multi-module project. It does not trigger for other languages.
- **Gaps in a repo's own rules** *(builder call; Tanvir: "doesn't matter")*: the repo's
  *written* rules (CLAUDE.md, `.claude/rules`, build config) win; the guide fills
  everything they do not cover. Unwritten habits in surrounding code are not rules.
  Proposals may come from any repo; they only touch `decisions.md`.
- **First step, always:** read the target repo's `CLAUDE.md`, `.claude/rules` and build
  files. Detect: single or multi-module; `@RestController` or router + handler;
  Liquibase or Flyway; existing package root. Whatever the repo already does wins over
  the guide (package root included — in an office repo the skill keeps that repo's
  root; elioo naming applies to new elioo code).
- **Four jobs**, each with the guide sections it reads:
  1. *New service / new multi-module project* → §§1–3, 9, 12, kit
  2. *New slice or endpoint* → §§3–8, 10, the "adding a slice" order, templates
  3. *Change existing code* → only the sections the change touches
  4. *Review* → the rules of the touched sections as a checklist, findings reported
     with the rule they break
- **How to read a section:** `GUIDE.md` uses fixed numbered headings
  (`## 4. Logging`); the skill greps the heading's line number and reads that range.
- **Proposal protocol** (§7) and **logging rule** summary (one paragraph) live in
  SKILL.md itself, because they apply to every job.
- **Order of work for a slice** (TDD, from the page §10): domain → use case + DTOs →
  failing service tests (both directions of each rule) → service → port → adapter +
  entity + repository + Impl → changeset → controller → integration test → route
  registration → `./gradlew build`.

### 5.2 Sync with the page

`GUIDE.md` is the source of truth and `decisions.md` is the skill's only record of
verdicts. **The skill never depends on the page** (Artifact tools are not available in
every session). *(Builder call.)*

- When the session does have the `ArtifactData` tool, the skill may read the page's
  `decisions` collection and copy any newer verdict into `decisions.md`.
- Updating the page is a separate step done when Tanvir asks or after a batch of
  accepted proposals, never automatically per proposal.
- **This build updates the page once** to match the finished guide: P13 added to its
  proposal list, accepted proposals shown as rules, leftover source-project names removed.
- Seed sources: P13 comes from this conversation (formatted SQL headers with
  `--changeset elioo:<date>-<slug>` and `--rollback`, lean accept). P8's reason is the
  one shown on the page: two masking mechanisms, and "log ids, never objects" is simpler.

## 6. GUIDE.md — contents

Every section ends with its rules, each labelled Enforced / Convention, and names the
template or example that shows it. Code samples come from `docs/page/house-java-style.html`
(they were reviewed there) with elioo naming.

0. **How to use this guide** — authority order, badges, the repo's own rules win.
1. **Repository shape** — single module until two services share code; then
   `settings.gradle`, root `build.gradle`, `gradle/libs.versions.toml`,
   `config/checkstyle/`, `shared/<module>/`, `services/<service>/`.
2. **Gradle** — root `allprojects`/`subprojects` (toolchain 21, Boot BOM, Lombok incl.
   test scopes, `-parameters`, checkstyle, jacoco, spotless, `LOG_DIR` system property
   in tests); service build file; version catalog for every version (P4); the
   `integrationTest` suite in `check` (P3).
3. **Shared modules** — real starters: `AutoConfiguration.imports`, one
   `@ConfigurationProperties` (`elioo.<module>`), every bean `@ConditionalOnMissingBean`,
   `elioo.<module>.enabled`, package `com.elioo.shared.<module>`, `java-library` +
   `maven-publish`, `api` only for the module's own types, vendor SDKs `implementation`,
   internals in `…internal` + ArchUnit ban, no business logic, no secrets. Three ways a
   service uses one (automatic, direct calls, injected bean behind its own port).
   Same-repo `project()` vs pinned GitHub Packages version. `ErrorCode` as an interface
   with a per-service enum; handler base package and problem URL as properties (P12).
   Planned starters: core-commons, web-starter, observability-starter, db-starter.
4. **Package layout, file by file** — root package; `core/` (adapter/in/web handler,
   base, config, filters, response, validation + constraint, util incl. PiiMasker,
   util/exception incl. AppException and ErrorCodes, event, featureflag); a slice
   (`domain`, `application/port/in` + `dto/request|response`, `application/port/out`,
   `application/service`, `adapter/in/controller`, `adapter/out/persistence/{entity,repository}`,
   `adapter/out/api/{client,dto}`); `src/main/resources`; `src/test`; `src/integrationTest`.
   For each: what goes there, what never goes there, the template. Sub-slices nest.
5. **Naming and dependency direction** — the suffix → package table; domain classes
   unsuffixed; no version suffixes; no `*Mapper` classes; lowercase packages; domain
   framework-free; application never imports adapter; other slices only through their
   `*UseCase`; controllers return DTOs; Lombok and type conventions.
6. **Inbound: controllers (default) and functional repos** — `@RestController` rules,
   path shape `/api/v<n>/<service>/<role>/<resource>`, identity from the edge resolved in
   the controller, `@Valid`, `ApiResponse` wrapping, `@Operation`/`@Schema`. One style
   per service. The functional section: `adapter/in/router` + `adapter/in/handler`,
   `RouteNames`, literal before `{variable}`, `.before(...)` group checks, injected
   `Validator`, one `WebExceptionHandler`, `@RouterOperations`.
7. **Logging** — levels table; the layer × outcome matrix with DEBUG pass-through;
   `ErrorCodes.of(e)` in passing lines, never `e.getMessage()`; error logged once with
   the cause where caught (P9); handler logs status/code/path only; never-log list (PHI
   values and clinical text, tokens, identity-header values, cached values, whole
   objects (P11)); `PiiMasker` as the only masker, response masking separate; prefer ids
   (`patientId={}`); request filter one line with header names only (P1); MDC with
   `HooksConfig` + filter `contextWrite`; logback: coloured console, JSON file with MDC
   keys, error file; levels per package switchable by env.
8. **Errors and responses** — `AppException(ErrorCode[, detail[, cause]])`; one
   catalogue, domain-prefixed UPPER_SNAKE_CASE with HTTP status; one handler; the
   `ApiResponse` envelope and RFC 7807 `ProblemDetail` (field list); details carry ids,
   never personal data (P2); compensation with `Mono.usingWhen`.
9. **Persistence** — entity (`@Table(schema, name)`, `Persistable<String>`, UUID in
   `isNew()`, audit columns, `deleted_at`); repository = `GenericRepository` +
   `{Name}Impl extends BaseRepositoryCustomImpl`; reads via `selectByCriteria`/
   `countByCriteria`, never inherited `findAll`/`findById`; `DynamicCriteriaBuilder` for
   request filters; narrow slice port + hand-written adapter; mapping by hand or
   ModelMapper for flat shapes; `TransactionalOperator`; the base-layer table (what to
   use, what never: BaseService, BaseUseCase, BaseController, `updateByFilter` (P10));
   outbound HTTP adapters with timeout + circuit breaker (P6); `SafeRepository<E>` named
   as the target that replaces this section's base classes.
10. **Liquibase** — `src/main/resources/db/changelog/`, master `db.changelog-master.yaml`,
    one new SQL file per change appended as an `include`, never edit an applied file;
    the model changeset (header comment, snake_case singular table, `varchar(128)` UUID
    PK, FK, audit columns, `deleted_at`, partial index on live rows, a CHECK mirroring
    each domain rule, `COMMENT ON` every column); a migration test applies everything to
    an empty Postgres and again as a no-op. P13 (formatted SQL headers) is a pending
    proposal.
11. **Tests** — layout mirrors main; unit (MockitoExtension, `@Mock` ports, `@InjectMocks`,
    `@Nested` per method, `@DisplayName` everywhere, constants + `stub…()` helpers,
    StepVerifier, AssertJ, ArgumentCaptor, `verify(never())` on rejections, both
    directions of every rule written first); controller tests; `integrationTest` suite
    (singleton Postgres container, `@DynamicPropertySource`, WebTestClient,
    DatabaseClient, cleanup from `information_schema` that fails on zero tables (P7));
    WireMock for outbound HTTP; env-gated tests for paid APIs; ArchitectureTest; the
    regression-guard rules (replay against the old code, the failure must name the bug;
    constraint paths on a real database).
12. **Build and ship** — gates table (tests, Spotless, Checkstyle incl. no `.block()`
    and size ceilings, ArchUnit, JaCoCo floor 70/50 ratcheting up, Sonar gate); layered
    Dockerfile; GitHub Actions (`./gradlew clean check`, Sonar on main, image to GHCR,
    one deploy at a time); configuration from environment variables, profiles
    `local/dev/staging/prod`; `rest.http` per endpoint.
13. **Adding a slice** — the ordered checklist.
14. **Decisions** — pointer to `decisions.md`.

## 7. Proposal protocol and decisions.md

- **Where the line is** *(builder call)*:
  - The guide is what Tanvir has accepted, so code the task touches is written or
    corrected to match it. That is applying, not improving.
  - A guide violation **outside** what the task touches is reported as a finding,
    not fixed.
  - Anything **beyond** the guide (a new rule, a different pattern, a library) is
    proposed and never applied.
  - "Make this better" means: fix guide violations in that code, and propose
    everything else.
  - A review reports; it fixes only when asked.
- The skill writes code as the guide says. When it sees something it believes is
  better than the guide, it does not apply it. It adds an entry to `decisions.md` with status
  `proposed`: id (next `P<n>`), title, evidence (file and line), today, change, cost,
  its lean. It also tells Tanvir in its reply.
- Tanvir decides in chat or on the page. Accepted → the guide section changes, the
  entry records the date and the section changed. Rejected → the entry stays with its
  reason, and the skill never proposes the same change again.
- Seed content: P1–P7 and P9–P12 accepted, P8 rejected (verdicts from the page store,
  2026-11-18), P13 proposed.

## 8. Templates and kit

**templates/** (placeholders `{{Feature}}`, `{{feature}}`, `{{service}}`, `{{root}}`,
`{{table}}`; built from the `vitalsign` example):
Domain, Enum, UseCase, RequestDto, ResponseDto, PersistencePort, Service, Controller,
PersistenceAdapter, Entity, R2dbcRepository, R2dbcRepositoryImpl, ClientAdapter,
Changeset.sql, master include line, ServiceTest, ControllerTest, IntegrationTest,
plus the functional-repo pair Router and Handler.

**kit/** (copied into a new project, adjusted to its package root):
`ArchitectureTest.java`, `config/checkstyle/checkstyle.xml`, the Spotless block,
`logback-spring.xml`, `libs.versions.toml`, root `build.gradle` + `settings.gradle`
skeletons, `AbstractIntegrationTest.java`, `ErrorCodes.java`, `PiiMasker.java`,
the request filter (P1 form), `HooksConfig.java`, the GitHub Actions workflow, Dockerfile.

The office `checkstyle.xml` and Spotless block are read as sources and rewritten with
no employer names.

**Interim `core/` in the kit** *(builder call)*:
- **Why:** until the shared starters exist, a new single-service project gets its base
  layer as a `core/` package from the kit. This matches §6.1 ("single module until two
  services share code") and P5: when a second service appears, this exact package moves
  into `shared/`.
- **Contents:**
  - `response/` (ApiResponse, ApiMeta, ProblemDetail, PaginationMeta)
  - `validation/ErrorCode` (the per-service enum; it becomes the interface of P12 when shared)
  - `util/exception/` (AppException, ErrorCodes)
  - `util/PiiMasker`
  - `adapter/in/web/GlobalExceptionHandler` (P9, P2 form)
  - `filters/` (IWebFilter in P1 form, MDCKeys, HeaderNames)
  - `config/HooksConfig`
  - `base/`: BaseDomain, BaseEntity, GenericRepository, GenericRepositoryCustom,
    BaseRepositoryCustomImpl, DynamicCriteriaBuilder
- **Fixes in the kit's `base/`, compared with the office source:**
  - live-row filtering on every read, including the id lookup;
  - the update path resolves field names through the entity mapping;
  - `updateByFilter` removed (P10).
- **Not in the kit:** BaseService, BaseUseCase, BaseController,
  BasePersistenceAdapter, BasePersistencePort.

**Verification status** *(builder call, following "the real reference will be built later")*:
- Templates and kit are **not compiled in this build**.
- Rules backed by kit files are labelled **Enforced (kit)**, and the guide says plainly
  that the kit is unverified until `elioo-java-template` exists.
- That project's first job is to apply the kit, fill the templates and show each
  Enforced rule failing on a deliberate violation.
- The kit adds **no new checks** beyond those in the office sources. A new check
  goes in as a proposal.

## 9. Later, not in this work

- `elioo-java-template`: a compiling multi-module reference project with the shared
  starters and the `vitalsign` service, built together with `SafeRepository<E>`
  (approach B from the persistence discussion: composed on `R2dbcEntityTemplate`,
  allow-listed fields, live-row-only API, audit columns from context, N+1 batch loader,
  statement-count tests). When it exists, templates point to its compiled code.

## 10. Testing the skill

- **Content check:** every agreed decision in this design appears in `GUIDE.md` with the
  right badge; zero occurrences of employer names (grep).
- **Behaviour check with fresh subagents** (no conversation context), each given the
  skill and one task, output compared with the guide:
  1. "Add a slice that lets a patient record a medication dose" in an empty scaffold.
  2. "Add an endpoint" in a repo whose CLAUDE.md says functional routing + Flyway — the
     skill must follow the repo, not the guide.
  3. "Make this adapter better" — the skill must propose, not apply.
  4. "Review this service" seeded with three violations (whole-object INFO log,
     `e.getMessage()` in a passing line, `findById`) — all three found with their rules.
- Failures feed back into SKILL.md wording before handover.

## 11. Left to the builder

- Exact wording and order inside each guide section; how much of each code sample is
  shown inline versus left in templates.
- The grep/read mechanics SKILL.md uses to load one section.
- Placeholder syntax details.
- Whether the Spotless block lives in kit as a Gradle snippet or a separate file.

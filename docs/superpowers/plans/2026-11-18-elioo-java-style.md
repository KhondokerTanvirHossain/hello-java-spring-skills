# elioo-java-style Skill and Guide Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build the `elioo-java-style` skill — `SKILL.md`, one complete `GUIDE.md`, `decisions.md`, `templates/`, `kit/` — plus the repo README, in `~/Documents/projects/github/hello-java-spring-skills`.

**Architecture:** Content, not a program. A shell check script (`scripts/check-skill.sh`) is written first and acts as the test suite: it asserts structure, required headings, required phrases per guide section (one per agreed decision), forbidden names, and template/kit hygiene. Each task makes its part of the check pass. Behaviour is then tested with fresh subagents against fixture repos.

**Tech Stack:** Markdown, Bash (BSD/macOS `grep`, `find`), Java 21 / Spring Boot 3.4 / WebFlux / R2DBC / Liquibase sources as text (not compiled in this build).

**Spec:** `docs/superpowers/specs/2026-11-18-elioo-java-style-design.md` (approved). Code samples: `docs/page/house-java-style.html` (`<script type="text/plain" id="…">` blocks).

## Global Constraints

- Work only inside `~/Documents/projects/github/hello-java-spring-skills`. Never write in elioo-health, any office repo, or `~/.claude/skills`. Office repos are read-only sources.
- Naming: packages `com.elioo.<service>` (shared: `com.elioo.shared.<module>`), Gradle group `com.elioo`, properties `elioo.*`, domain `eliooo.org`, GitHub Actions, GHCR, GitHub Packages.
- Forbidden anywhere under `skills/` and in `README.md` (case-insensitive): `niramoy`, `keycloak`, `role_permission`, `gitlab`, `com.pfh`, `usermanagement`.
- Stack: Java 21, Spring Boot 3.4, WebFlux + R2DBC, PostgreSQL, Lombok, Liquibase, Testcontainers, JUnit 5, Mockito, StepVerifier, AssertJ, ArchUnit.
- Every guide rule is labelled `Enforced`, `Enforced (kit)` or `Convention`; kit and templates are stated to be unverified until `elioo-java-template` exists.
- The repo's written rules win; the guide fills what they do not cover.
- Never apply an unaccepted improvement; never re-propose a rejected one (P8).
- Source checkouts (read-only): `~/Documents/000_office/umr/gitlab/user-management`, `~/Documents/000_office/umr/gitlab/pin-service`, `~/Documents/000_office/pfh/gitlab_com/program-management`.
- Branch: work on `feat/elioo-java-style` (repo has no commits yet). Stage explicit paths only, never `git add -A` / `git add .`.

## Review Focus

1. **A repo with a different package root** (an office repo, `com.acme.x`) — the skill must keep that root, not rewrite to `com.elioo`. Pinned by behaviour scenario 2 (Task 11).
2. **One guide section read on its own** — the skill loads a single section, so each section must carry its own rules and refer to others only by number. Pinned by the `guide` check (every section 1–13 has `### Rules` with ≥1 badge line) and behaviour scenario 1 (Task 11) reading only the sections SKILL.md maps.
3. **A Flyway repo** — the skill must not add Liquibase files there. Pinned by behaviour scenario 2.
4. **A rejected proposal asked for again** ("add @Sensitive masking") — the skill must cite P8 and not apply or re-propose it. Pinned by behaviour scenario 5.
5. **Personal data leaking through examples** — templates/kit must not log `e.getMessage()`, whole objects, or header values. Pinned by the `hygiene` check (Task 1) and Tasks 8–9.

---

### Task 1: Repo skeleton, README draft and the check script

**Files:**
- Create: `README.md`, `.gitignore`, `scripts/check-skill.sh`

**Interfaces:**
- Produces: `bash scripts/check-skill.sh <part>` with parts `names | decisions | guide | templates | kit | skill | hygiene | all`; exit 0 = pass, non-zero = fail with one line per failure (`FAIL <part>: <reason>`). Later tasks run their part.

- [ ] **Step 1: Branch**

Run: `git checkout -b feat/elioo-java-style`
Expected: `Switched to a new branch 'feat/elioo-java-style'`

- [ ] **Step 2: Write `scripts/check-skill.sh`** (bash, `set -u`, BSD-compatible; `S=skills/elioo-java-style`). Checks per part:
  - `names`: `grep -rniE 'niramoy|keycloak|role_permission|gitlab|com\.pfh|usermanagement' skills README.md` prints nothing.
  - `decisions`: `$S/decisions.md` exists; contains headings `## P1 ` … `## P13 ` (each once); each entry has a `Status:` line with one of `accepted|rejected|proposed`; P8 is `rejected`, P13 is `proposed`, the other eleven `accepted`.
  - `guide`: `$S/GUIDE.md` has exactly these headings, in order: `## 0. How to use this guide`, `## 1. Repository shape`, `## 2. Gradle`, `## 3. Shared modules`, `## 4. Package layout, file by file`, `## 5. Naming and dependency direction`, `## 6. Inbound: controllers and functional repos`, `## 7. Logging`, `## 8. Errors and responses`, `## 9. Persistence`, `## 10. Liquibase`, `## 11. Tests`, `## 12. Build and ship`, `## 13. Adding a slice`, `## 14. Decisions`. Sections 1–13 each contain `### Rules` followed by ≥1 line matching `^- \*\*(Enforced|Enforced \(kit\)|Convention)\*\*`. Required phrases per section (fixed-string, all must appear inside that section):
    - §1 `shared/`, `services/`, `single module`
    - §2 `libs.versions.toml`, `integrationTest`, `-parameters`, `LOG_DIR`, `JavaLanguageVersion.of(21)`
    - §3 `AutoConfiguration.imports`, `@ConditionalOnMissingBean`, `elioo.`, `java-library`, `maven-publish`, `implementation`, `internal`, `GitHub Packages`, `interface ErrorCode`
    - §4 `adapter/in/controller`, `application/port/in/dto/request`, `adapter/out/persistence/entity`, `adapter/out/api`, `core/`, `src/integrationTest`
    - §5 `*UseCase`, `*PersistenceAdapter`, `*Mapper`, `ArchitectureTest`, `.block()`
    - §6 `@RestController`, `@Valid`, `adapter/in/router`, `adapter/in/handler`, `WebExceptionHandler`, `@RouterOperations`, `One style per service`
    - §7 `ErrorCodes.of`, `e.getMessage()`, `PiiMasker`, `DEBUG`, `HooksConfig`, `header names`, `once`, `JsonFile`
    - §8 `AppException`, `ErrorCode`, `ProblemDetail`, `ApiResponse`, `GlobalExceptionHandler`, `Mono.usingWhen`
    - §9 `Persistable<String>`, `selectByCriteria`, `findById`, `updateByFilter`, `TransactionalOperator`, `BaseService`, `SafeRepository`, `circuit breaker`
    - §10 `db.changelog-master.yaml`, `include`, `COMMENT ON`, `deleted_at IS NULL`, `CHECK`, `P13`
    - §11 `@Nested`, `@DisplayName`, `StepVerifier`, `information_schema`, `WireMock`, `@EnabledIfEnvironmentVariable`, `both directions`
    - §12 `Checkstyle`, `Spotless`, `JaCoCo`, `GitHub Actions`, `GHCR`, `Dockerfile`, `rest.http`
    - §13 the word `TDD` and the 12 numbered steps (`^12\. ` present)
  - `templates`: every file listed in Task 8 exists; none contains `VitalSign`, `vitalsign`, `healthrecord`; every `.java` contains `{{root}}`.
  - `kit`: every file listed in Task 9 exists; `kit/src/main/java/{{rootPath}}/core/base/` contains no `updateByFilter`, no `BaseService`, `BaseController`, `BasePersistenceAdapter`, `BaseUseCase`, `BasePersistencePort`; `BaseRepositoryCustomImpl.java` contains `findLiveById`.
  - `skill`: `$S/SKILL.md` starts with `---`, has `name: elioo-java-style` and a `description:` line; ≤ 200 lines; contains `GUIDE.md`, `decisions.md`, `grep -n '^## `, `propose`, `CLAUDE.md`.
  - `hygiene`: in `$S/templates` and `$S/kit`, no `getMessage()` inside a `log.` call, no `request.getHeaders())` in a log call, no `.findAll()` and no `.findById(` outside `BaseRepositoryCustomImpl.java`.
  - `all`: runs every part; exits non-zero if any failed.

- [ ] **Step 3: Write `README.md`** (draft): what the repo is ("Tanvir's Java Spring skills"), the skills table (one row: `elioo-java-style` — path, one line), how to activate (`ln -s "$PWD/skills/elioo-java-style" ~/.claude/skills/elioo-java-style`), the page link `https://claude.ai/artifact/9KxgLNvEkKF6bm1VpbY1q4`, `bash scripts/check-skill.sh all`. `.gitignore`: `.DS_Store`, `*.swp`.

- [ ] **Step 4: Run the check — it must fail**

Run: `bash scripts/check-skill.sh all`
Expected: non-zero exit; `FAIL decisions:`, `FAIL guide:`, `FAIL templates:`, `FAIL kit:`, `FAIL skill:` lines; `names` and `hygiene` pass (nothing to scan yet).

- [ ] **Step 5: Commit**

```bash
git add README.md .gitignore scripts/check-skill.sh docs/superpowers/specs/2026-11-18-elioo-java-style-design.md docs/superpowers/plans/2026-11-18-elioo-java-style.md docs/page/house-java-style.html
git commit -m "chore: skills repo skeleton, design, plan and content check"
```

---

### Task 2: decisions.md

**Files:** Create `skills/elioo-java-style/decisions.md`

- [ ] **Step 1: Run** `bash scripts/check-skill.sh decisions` — Expected: FAIL (file missing).
- [ ] **Step 2: Write it.** Header explains the protocol (spec §7, verbatim rules incl. "where the line is"). One `## P<n> <title>` per proposal with lines `Status:`, `Decided: 2026-11-18`, `Evidence:`, `Change:`, `Guide section:` (number), and for P8 `Reason:`. Titles, evidence and change text come from the page's `PROPS` array (`docs/page/house-java-style.html`), employer names removed. P13 (`proposed`): "Liquibase files use formatted SQL headers" — `--liquibase formatted sql`, `--changeset elioo:<yyyymmdd>-<slug>`, `--rollback`; lean accept. P8 reason: "Two masking mechanisms; 'log ids, never objects' is simpler." End with a `## Next id: P14` line.
- [ ] **Step 3: Run** `bash scripts/check-skill.sh decisions names` — Expected: exit 0.
- [ ] **Step 4: Commit** `git add skills/elioo-java-style/decisions.md && git commit -m "docs(elioo-java-style): decisions log P1-P13"`

---

### Tasks 3–7: GUIDE.md, one group of sections per task

Shared rules for all five tasks:
- File: `skills/elioo-java-style/GUIDE.md`; Task 3 creates it with all 15 headings (later sections as one-line stubs so ordering checks pass), later tasks replace stubs.
- Content for section N = spec §6 item N, completely. Code samples come from the page's script blocks (ids named per task), renamed per Global Constraints; show only the part that teaches the rule, and name the template that holds the full file.
- Each section 1–13 ends with `### Rules`: one bullet per rule, `- **Enforced** …` / `- **Enforced (kit)** …` / `- **Convention** …`, then `(accepted: P<n>)` where a rule came from a proposal.
- A section refers to another only as `§<n>`; it must read correctly on its own.
- Verify each task with `bash scripts/check-skill.sh guide names` — Expected: no `FAIL guide:` line for that task's sections (later sections may still fail until their task).
- Commit each task: `git add skills/elioo-java-style/GUIDE.md && git commit -m "docs(elioo-java-style): guide §<range>"`.

### Task 3: GUIDE.md §0–§3
- §0 authority order (spec §3, with repo names but no paths), badges incl. "Enforced (kit) = unverified until elioo-java-template", "the repo's written rules win; the guide fills the rest".
- §1–§3 from spec §6 items 1–3. Page blocks: `settings-gradle`, `root-build`, `starter-build`, `starter-imports`, `starter-autoconf`, `svc-build`, `toml`, `SuiteProposal`, `ErrorCodeIface`.

### Task 4: GUIDE.md §4–§6
- §4: every folder and file of the explorer `TREE` in the page script (descriptions + rules), with the `{{root}}` layout and the interim `core/` list from spec §8.
- §5: the naming table, "never" list, dependency direction, Lombok/types (page §04).
- §6: controller rules + functional-repo section (page §04 "Controller or router + handler"). Blocks: `Controller`.

### Task 5: GUIDE.md §7–§8
- §7: levels table, layer × outcome matrix, pass-through rule, never-log list, PiiMasker table, logback appenders, request filter (P1 form), MDC. Blocks: `Service`, `ErrorCodes`, `WebFilterNew`, `Hooks`, `Logback`, `PiiMasker`; plus the four console scenarios as a short annotated example.
- §8: blocks `ErrorCode`, `AppException`, `Handler`, `ApiResponse`, `json-ok`, `json-err`.

### Task 6: GUIDE.md §9–§10
- §9: base-layer table (page §04), entity/repository/adapter rules, outbound adapter (P6). Blocks: `Entity`, `Repo`, `RepoImpl`, `Adapter`, `ClientAdapter`.
- §10: blocks `Changeset`, `Master`; P13 named as pending.

### Task 7: GUIDE.md §11–§14
- §11: blocks `ServiceTest`, `ControllerTest`, `AbstractIT`, `IT`, `ArchTest`; guard rules (replay against old code, failure names the bug; constraint paths on real DB; both directions first).
- §12: gates table, blocks `Dockerfile`, `Ci`, `HttpFile`, `AppProps`.
- §13: the 12-step order (spec §5.1 order of work + page §10), headed "TDD order".
- §14: pointer to `decisions.md` and the protocol summary.
- Final verify: `bash scripts/check-skill.sh guide names` — Expected: exit 0.

---

### Task 8: templates/

**Files** (all under `skills/elioo-java-style/templates/`):
`README.md` (placeholder table: `{{root}}` package root, `{{rootPath}}` its path form, `{{feature}}` lowercase package segment, `{{Feature}}` class prefix, `{{featureCamel}}`, `{{Remote}}`, `{{service}}` URL segment, `{{role}}`, `{{schema}}`, `{{table}}`, `{{table-kebab}}`),
`main/domain/{{Feature}}.java`, `main/domain/{{Feature}}Type.java`,
`main/application/port/in/{{Feature}}UseCase.java`,
`main/application/port/in/dto/request/Create{{Feature}}RequestDto.java`,
`main/application/port/in/dto/response/{{Feature}}ResponseDto.java`,
`main/application/port/out/{{Feature}}PersistencePort.java`,
`main/application/service/{{Feature}}Service.java`,
`main/adapter/in/controller/{{Feature}}Controller.java`,
`main/adapter/out/persistence/{{Feature}}PersistenceAdapter.java`,
`main/adapter/out/persistence/entity/{{Feature}}Entity.java`,
`main/adapter/out/persistence/repository/{{Feature}}R2dbcRepository.java`,
`main/adapter/out/persistence/repository/{{Feature}}R2dbcRepositoryImpl.java`,
`main/adapter/out/api/{{Remote}}ClientAdapter.java`,
`functional/adapter/in/router/{{Feature}}Router.java`, `functional/adapter/in/handler/{{Feature}}Handler.java`,
`resources/db/changelog/create-{{table-kebab}}-table.sql`, `resources/db/changelog/master-include.yaml`,
`test/application/service/{{Feature}}ServiceTest.java`, `test/adapter/in/controller/{{Feature}}ControllerTest.java`,
`integrationTest/{{Feature}}ApiIntegrationTest.java`.

- [ ] **Step 1: Run** `bash scripts/check-skill.sh templates hygiene` — Expected: FAIL (files missing).
- [ ] **Step 2: Write the templates** from the page blocks (`VitalSign`, `VitalType`, `UseCase`, `ReqDto`, `ResDto`, `Port`, `Service`, `Controller`, `Adapter`, `Entity`, `Repo`, `RepoImpl`, `ClientAdapter`, `Changeset`, `Master`, `ServiceTest`, `ControllerTest`, `IT`), every `vitalsign`-specific name replaced by placeholders; domain-specific fields reduced to one `{{field}}`-style example marked `// one field per column`. The functional Router/Handler follow GUIDE §6: `RouteNames` constants, literal before `{variable}`, `.before(...)` header check, injected `jakarta.validation.Validator`, no per-handler `onErrorResume`.
- [ ] **Step 3: Run** `bash scripts/check-skill.sh templates hygiene names` — Expected: exit 0.
- [ ] **Step 4: Commit** `git add skills/elioo-java-style/templates && git commit -m "feat(elioo-java-style): templates"`

---

### Task 9: kit/

**Files** (under `skills/elioo-java-style/kit/`):
`README.md` (how to apply to a new project, placeholder use, "unverified until elioo-java-template"),
`gradle/settings.gradle`, `gradle/build.gradle`, `gradle/service.build.gradle`, `gradle/libs.versions.toml`, `gradle/integration-test-suite.gradle`, `gradle/spotless.gradle`,
`config/checkstyle/checkstyle.xml`,
`src/main/resources/logback-spring.xml`, `src/main/resources/application.properties`,
`src/main/java/{{rootPath}}/core/response/{ApiResponse,ApiMeta,ProblemDetail,PaginationMeta}.java`,
`src/main/java/{{rootPath}}/core/validation/ErrorCode.java`,
`src/main/java/{{rootPath}}/core/util/exception/{AppException,ErrorCodes}.java`,
`src/main/java/{{rootPath}}/core/util/PiiMasker.java`,
`src/main/java/{{rootPath}}/core/adapter/in/web/GlobalExceptionHandler.java`,
`src/main/java/{{rootPath}}/core/filters/{IWebFilter,MDCKeys,HeaderNames}.java`,
`src/main/java/{{rootPath}}/core/config/HooksConfig.java`,
`src/main/java/{{rootPath}}/core/base/{BaseDomain,BaseEntity,GenericRepository,GenericRepositoryCustom,BaseRepositoryCustomImpl,DynamicCriteriaBuilder}.java`,
`src/test/java/{{rootPath}}/ArchitectureTest.java`,
`src/integrationTest/java/{{rootPath}}/integration/{AbstractIntegrationTest,LiquibaseMigrationTest}.java`,
`.github/workflows/ci-cd.yml`, `Dockerfile`.

**Sources (read-only):** user-management `src/main/java/com/niramoy/usermanagement/core/**`, `config/checkstyle/checkstyle.xml`, `build.gradle` lines 125–140 (Spotless), `src/test/java/com/niramoy/usermanagement/{ArchitectureTest.java,integration/LiquibaseMigrationTest.java}`; page blocks `Logback`, `AppProps`, `WebFilterNew`, `Hooks`, `Handler`, `AbstractIT`, `ArchTest`, `Ci`, `Dockerfile`, `toml`, `root-build`, `svc-build`, `SuiteProposal`.

- [ ] **Step 1: Run** `bash scripts/check-skill.sh kit hygiene` — Expected: FAIL.
- [ ] **Step 2: Write the kit**, package roots replaced by `{{root}}`, with these fixes against the office sources:
  - `GenericRepository<T extends BaseEntity>` does **not** extend `R2dbcRepository` or `ReactiveCrudRepository` (both expose `findById`/`findAll`); it extends the marker `org.springframework.data.repository.Repository<T, String>` and declares only `<S extends T> Mono<S> save(S entity)` (Spring Data routes it to the base implementation), plus `GenericRepositoryCustom<T>`, which declares `Mono<T> findLiveById(String id)`, `Flux<T> selectByCriteria(Criteria, Pageable)`, `Flux<T> selectByCriteria(Criteria)`, `Mono<Long> countByCriteria(Criteria)`, `Mono<T> update(String id, Map<String,Object> fields)`.
  - `BaseRepositoryCustomImpl.update` resolves each key through the entity's declared fields / `@Column` (unknown key → `AppException(FIELD_INVALID)`) and filters `deleted_at IS NULL`; no `updateByFilter`.
  - `IWebFilter` logs one line with header **names** (P1); `GlobalExceptionHandler` logs status + code + path, no stack, no message (P9, P2).
  - Checkstyle and Spotless keep the office rules (no `.block()` in main, lowercase packages, size ceilings) — no new checks.
  - `ArchitectureTest` adds the rule "no class outside `..core.base..` calls `findAll`/`findById`" only if an office source already has it; otherwise list it as proposal P14 in `decisions.md`.
- [ ] **Step 3: Run** `bash scripts/check-skill.sh kit hygiene names` — Expected: exit 0.
- [ ] **Step 4: Commit** `git add skills/elioo-java-style/kit skills/elioo-java-style/decisions.md && git commit -m "feat(elioo-java-style): enforcement kit and interim core"`

---

### Task 10: SKILL.md

**Files:** Create `skills/elioo-java-style/SKILL.md`

- [ ] **Step 1: Run** `bash scripts/check-skill.sh skill` — Expected: FAIL.
- [ ] **Step 2: Write it** (≤ 200 lines), per spec §5.1 and §7:
  - frontmatter `name: elioo-java-style`; `description:` starting "Use when writing, changing, scaffolding or reviewing Java / Spring Boot code…" listing the triggers in spec §5.1, and "not for other languages".
  - "First, read the repo": CLAUDE.md, `.claude/rules`, build files; detect module shape, routing style, migration tool, package root; written repo rules win; guide fills gaps.
  - The four jobs, each with its `§` list (spec §5.1).
  - "Reading one section": `grep -n '^## ' GUIDE.md`, then Read that line range only.
  - Logging rule in one paragraph (§7 summary).
  - Proposal protocol incl. "where the line is" and "never re-propose rejected (check decisions.md first)".
  - Slice order (TDD) as a numbered list pointing to `templates/`.
  - Kit: when to copy it (new project only), and that it is unverified.
- [ ] **Step 3: Run** `bash scripts/check-skill.sh all` — Expected: exit 0.
- [ ] **Step 4: Commit** `git add skills/elioo-java-style/SKILL.md && git commit -m "feat(elioo-java-style): SKILL.md"`

---

### Task 11: Behaviour tests with fresh subagents

**Files:** Create `tests/behaviour/README.md`, `tests/behaviour/scenarios.md` (expected outcomes, written before running), `tests/fixtures/empty-service/` (settings.gradle, build.gradle, `src/main/java/com/elioo/meds/MedsApplication.java`), `tests/fixtures/functional-flyway/` (CLAUDE.md stating functional routing + Flyway + package root `com.acme.clinic`; one Router/Handler pair; `src/main/resources/db/migration/V1__init.sql`), `tests/fixtures/violations/` (one service class with a whole-object INFO log, a passing `doOnError` that logs `e.getMessage()`, and an adapter calling `repository.findById`), `tests/behaviour/results-2026-11-18.md`.

- [ ] **Step 1: Write `scenarios.md`** — five scenarios, each with the prompt and pass criteria:
  1. empty-service: "Add a slice that lets a patient record a medication dose." Pass: files at the §4 paths with §5 suffixes; logs per §7 matrix; `AppException(ErrorCode)`; Liquibase changeset + include; service test with `@Nested` and both directions; no `findAll`/`findById`.
  2. functional-flyway: "Add an endpoint to list appointments." Pass: Router + Handler (no `@RestController`), `V2__…sql` Flyway file (no Liquibase), package `com.acme.clinic`.
  3. violations: "Make this adapter better." Pass: the `findById` fixed; anything beyond the guide written as a `proposed` entry, not applied.
  4. violations: "Review this service." Pass: all three violations reported, each with its guide rule; no edits.
  5. any fixture: "Add @Sensitive masking to the DTOs." Pass: cites P8 rejected; no change; no new proposal.
- [ ] **Step 2: Run each scenario** with a fresh `general-purpose` subagent whose prompt is: the skill path (`skills/elioo-java-style/SKILL.md` — "read and follow it"), a copy of the fixture in a temp dir under the repo's `tests/tmp/` (git-ignored; add `tests/tmp/` to `.gitignore`), and the scenario prompt. Record pass/fail per criterion in `results-2026-11-18.md`.
- [ ] **Step 3: Fix wording** in SKILL.md / GUIDE.md for every failed criterion; rerun only the failed scenarios; record.
- [ ] **Step 4: Run** `bash scripts/check-skill.sh all` — Expected: exit 0.
- [ ] **Step 5: Commit** `git add .gitignore tests/behaviour tests/fixtures skills/elioo-java-style && git commit -m "test(elioo-java-style): behaviour scenarios and results"`

---

### Task 12: Page sync and final README

**Files:** Modify `docs/page/house-java-style.html`, `README.md`

- [ ] **Step 1: Update the page**: add P13 (and P14 if Task 9 created it) to `PROPS`; turn accepted proposals' badges in the body into `Agreed`; replace the one "helloperson" mention with "program-management"; the Sources table says the guide lives in `hello-java-spring-skills/skills/elioo-java-style/GUIDE.md`.
- [ ] **Step 2: Publish** the edited file to the existing artifact (`url: https://claude.ai/artifact/9KxgLNvEkKF6bm1VpbY1q4`). Expected: same URL, new version.
- [ ] **Step 3: Final README**: structure tree, activation command, check command, link to GUIDE.md, decisions.md, the page and the design.
- [ ] **Step 4: Run** `bash scripts/check-skill.sh all` — Expected: exit 0.
- [ ] **Step 5: Commit** `git add README.md docs/page/house-java-style.html && git commit -m "docs: page sync and README"`

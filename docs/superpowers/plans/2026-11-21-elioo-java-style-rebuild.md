# elioo-java-style Rebuild Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Apply the team's verdicts D1–D20 (and P13–P18) to the skill. Move the kit to Spring Boot 4.1.3 / Gradle 9.9.2, and prove the kit and templates by rendering them into a sample service that builds, tests, runs and fails on each rule's violation.

**Architecture:** First, a proof harness (`scripts/build-sample.sh`) turns `kit/` + `templates/` + `tests/sample/` fixtures into a real multi-module Gradle project under `build/sample/` and runs it. Every later task is TDD against that harness and against `scripts/check-skill.sh`:
1. Write the failing test (in kit/templates), or the violation fixture, or the check phrase.
2. Watch the harness or the check go red for the right reason.
3. Change kit, templates and the matching GUIDE.md section together.

Docs-only changes (SKILL.md, decisions.md, READMEs, page) come last.

**Tech Stack:**
- Java 21, Spring Boot 4.1.3 (Spring Framework 7, Jackson 3), WebFlux, R2DBC Postgres, Liquibase, Spring Security resource server, Micrometer Tracing (Brave)
- Lombok, MapStruct 1.6.3, JUG 5.2.0 (UUIDv7)
- ArchUnit 1.5.1, Checkstyle 14.4.0, Spotless plugin 8.12.0, JaCoCo
- Testcontainers 2.0.5, WireMock 3.13.2
- Docker, mock-oauth2-server 7.0.1

**Spec:** [docs/superpowers/specs/2026-11-21-team-review-decisions.md](../specs/2026-11-21-team-review-decisions.md) (binding), amending [2026-11-18-elioo-java-style-design.md](../specs/2026-11-18-elioo-java-style-design.md). Reasoning: https://claude.ai/artifact/H2MLMDaus3WJJjNVrz3Vy9

## Global Constraints

- **Where:** work only in `~/Documents/projects/github/hello-java-spring-skills`, on branch `feat/elioo-java-style`. Never touch elioo-health, the office repos or `~/.claude/skills`.
- **Names:** never write the employer's platform, package or permission-table names, its code host's name, `keycloak` or the reference service's name (in either spelling) in `skills/`, `README.md` or `docs/page/`. Use "the reference service" and "the team's package registry (GitHub Packages for elioo)".
- **Git:**
  - Stage explicit paths only; never `git add -A` or `git add .`.
  - Commits are conventional (`feat(elioo-java-style): …`, `fix(…)`, `test(…)`, `docs(…)`) and end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.
  - No push, PR or merge without asking Tanvir.
- **Versions** (in `kit/gradle/libs.versions.toml` only, nowhere else):

  | Library | Version |
  |---|---|
  | spring-boot | 4.1.3 |
  | spring-dependency-management | 1.1.7 |
  | spotless | 8.12.0 |
  | sonarqube | 7.6.0.18749 |
  | checkstyle | 14.4.0 |
  | testcontainers | 2.0.5 |
  | mapstruct | 1.6.3 |
  | lombok-mapstruct-binding | 0.2.0 |
  | springdoc | 3.1.1 |
  | archunit | 1.5.1 |
  | wiremock | 3.13.2 |
  | logstash | 9.0 |
  | resilience4j | 2.4.0 |
  | java-uuid-generator | 5.2.0 |

  - Gradle wrapper 9.9.2. Images: `postgres:17-alpine`, `ghcr.io/navikt/mock-oauth2-server:7.0.1`, `gradle:9.9.2-jdk21`, `eclipse-temurin:21-jre`.
  - **Ruling (planning):** springdoc is 3.1.1, not 3.2.1. The 3.2 line may target Boot 4.2. If 3.1.1 fails to start on 4.1.3, take the newest 3.x that starts, and ledger it.
- **Logs:**
  - Never personal data, in any line, stack traces included.
  - Tests use fictional values only (`01700000001`, `user-a`).
  - Log ids, never objects.
- **Placeholders:** every template `.java` keeps `{{root}}`. The renderer fails if any `{{` survives in `build/sample/`.
- **Every Enforced rule this plan adds** gets a violation fixture under `tests/sample/violations/<rule>/`. `build-sample.sh --violation <rule>` must exit non-zero and print the rule's name. The task reads that output: a red run for another reason does not count.
- **End of every task:** `bash scripts/check-skill.sh all` and `bash scripts/build-sample.sh` are green (from Task 2 on; Task 1 records the baseline red).
- **Docs:** a guide section changes in the same commit as the kit and template code it describes. Badges are `Enforced`, `Enforced (kit)` or `Convention`. Accepted rules carry `(accepted: P<n>)` or `(decided: D<n>)`.

## Review Focus

1. **Malformed UUID in a path** (`GET …/doses/not-a-uuid`): expect 400 `REQUEST_INVALID` in the envelope, not 500. Test in Task 5.
2. **Issuer unreachable at startup** (a developer runs without `docker compose up`): the app still starts, `/actuator/health` answers 200, and an API call answers 401. Test in Task 7.
3. **Concurrent requests:** 20 parallel requests with different subjects must not swap `userId` or `Trace-Id` in the MDC. Test in Task 9.
4. **Odd cause chains:** cyclic or suppressed causes in the message-free stack converter terminate, and no message from any of them is printed. Test in Task 9.
5. **Hostile `trace-id` header** (CRLF, 65 characters, Unicode, empty): replaced by a generated id, never echoed. Test in Task 9.

---

## File structure (what changes where)

Paths below are relative to `skills/elioo-java-style/`, unless they start with `scripts/` or `tests/`.

| Path | Responsibility | Task |
|---|---|---|
| `scripts/build-sample.sh` | Renders and builds the sample; modes `--kit-only`, `--functional`, `--violation <rule>`, `--up` | 1 |
| `tests/sample/values.env` | Placeholder values for the sample | 1 |
| `tests/sample/fixtures/**` | Owner slice `patient` (use case, ref DTO, adapter, changeset), sample error codes | 1, 5 |
| `tests/sample/violations/<rule>/**` | One violating file (or a patch) per Enforced rule | 4–9 |
| `.gitignore` | `build/`, `.gradle/`, `bin/` | 1 |
| `kit/gradle/*`, `kit/gradle/wrapper/gradle-wrapper.properties` | Boot 4 build, no phantom modules | 2 |
| `kit/src/main/java/{{rootPath}}/{{Application}}.java` | Boot application class | 2 |
| `kit/.../core/response/*`, `core/adapter/in/web/GlobalExceptionHandler.java` | D1 envelope; Spring's errors keep their status | 3 |
| `kit/.../core/config/ClockConfig.java` | `Clock` bean | 4 |
| `templates/main/domain/*`, `templates/main/application/port/in/dto/**` | D5/D6 domain, DTO records, D16 | 5 |
| `templates/main/adapter/out/persistence/mapper/{{Feature}}EntityMapper.java`, `templates/main/application/mapper/{{Feature}}ResponseMapper.java` | D9 MapStruct | 6 |
| `kit/.../core/security/*` | D4 | 7 |
| `kit/.../core/util/Ids.java`, `core/base/*`, `core/config/AuditingConfig.java`, `templates/resources/db/changelog/*` | D10, D11, D12, P14 | 8 |
| `kit/.../core/logging/*`, `core/filters/*`, `core/util/PiiMasker.java`, `logback-spring.xml` | D13, D17, D18, P18, `.block` regex | 9 |
| `kit/Dockerfile`, `kit/docker-compose.yml`, `kit/.github/workflows/ci-cd.yml` | D14, compose with log volume and mock issuer | 10 |
| `SKILL.md`, `decisions.md`, READMEs, `GUIDE.md` §0/§3/§13/§14, `docs/page/house-java-style.html`, `tests/behaviour/*` | D3, D19, D20, records, page sync, behaviour rerun | 11 |
| `kit/.../core/config/HooksConfig.java`, `core/response/ProblemDetail` builder statics using `Instant.now()` | **deleted** (Task 9) / rewritten (Task 3) | |

---

### Task 1: The proof harness, and the baseline red

**Files:**
- Create: `scripts/build-sample.sh`, `tests/sample/values.env`, `tests/sample/README.md`, `tests/sample/fixtures/` (owner slice, below)
- Modify: `.gitignore`

**Interfaces:**
- Produces:
  - `bash scripts/build-sample.sh [--kit-only|--functional|--violation <rule>|--up]`
    - Exit 0 on success.
    - Exit 1 with `FAIL sample: <reason>` and the log path (`build/sample-logs/<mode>.log`).
    - With `--violation`: exit 0 only if the build failed **and** the log contains the rule name listed in `tests/sample/violations/<rule>/EXPECT`.
  - Sample coordinates every later test uses: root `com.elioo.sample`, service `meds`, feature `medicationdose` / `MedicationDose`, owner `patient`, schema `meds`, table `medication_dose`, resource `doses`, role `patient`.
- Consumes: nothing.

The script does this:
1. `rm -rf build/sample`; lay out a multi-module repo:
   - root `settings.gradle`, `build.gradle`, `gradle/libs.versions.toml`, `gradle/*.gradle`, `config/`;
   - `services/meds/build.gradle` from `service.build.gradle`;
   - `services/meds/src/**` from `kit/src/**`, following the kit README table.
2. Unless `--kit-only`: render every template into the slice, following the templates README table. With `--functional`, use router/handler instead of the controller. Copy `tests/sample/fixtures/**` over the top.
3. Substitute placeholders in file contents and in paths from `values.env`. Then fail if `grep -rl '{{' build/sample` prints anything.
4. Wrapper:
   - copy `kit/gradle/wrapper/gradle-wrapper.properties` once it exists (Task 2);
   - generate `gradlew` with the first Gradle 9 binary found under `~/.gradle/wrapper/dists/gradle-9*/*/gradle-9*/bin/gradle`, running `gradle wrapper --gradle-version 9.9.2`;
   - fail with a clear message if none is found.
5. Run `./gradlew build --no-daemon --console=plain` (`--violation`: `./gradlew check`), output to the log file, and read the tail.
6. `--up` is a no-op printing `FAIL sample: --up not implemented` until Task 10.

- [ ] **Step 1: Write `tests/sample/values.env`.** One `KEY=value` per placeholder in both READMEs:
  - `root=com.elioo.sample`, `rootPath=com/elioo/sample`
  - `feature=medicationdose`, `Feature=MedicationDose`, `featureCamel=medicationDose`, `FEATURE=MEDICATION_DOSE`
  - `owner=patient`, `Owner=Patient`, `ownerCamel=patient`, `OWNER=PATIENT`, `owner_table=patient`
  - `Remote=DeviceHub`, `service=meds`, `role=patient`, `resource=doses`
  - `schema=meds`, `table=medication_dose`, `table-kebab=medication-dose`
  - `platform=elioo-sample`, `Application=SampleApplication`, `date=2026-11-21`
- [ ] **Step 2: Write the owner fixture** under `tests/sample/fixtures/services/meds/src/main/java/com/elioo/sample/patient/`. Leave it in the shape today's templates consume (Task 5 changes it):
  - `application/port/in/PatientUseCase.java`: `Mono<Patient> findByIdentity(String identity)`;
  - `domain/Patient.java`;
  - `adapter/out/persistence/PatientPersistenceAdapter.java`, using `DatabaseClient` with `SELECT id, identity FROM meds.patient WHERE identity = :identity AND deleted_at IS NULL`;
  - `application/service/PatientService.java`;
  - the changeset `src/main/resources/db/changelog/create-patient-table.sql` and its include line.

  The renderer also inserts the two codes the templates README requires into `ErrorCode`, after the line `// Domain codes go here, one block per slice`.
- [ ] **Step 3: Write `scripts/build-sample.sh`** as specified above. It uses `set -u` and BSD-compatible `sed -i ''` / `find`, the same style as `check-skill.sh`. Add `build/`, `.gradle/` and `bin/` to `.gitignore`.
- [ ] **Step 4: Prove the placeholder guard can fail.** Temporarily add a line `// {{nope}}` to a template, then run `bash scripts/build-sample.sh`.
  Expected: exit 1 with `FAIL sample: unrendered placeholder in …`. Remove the line.
- [ ] **Step 5: Run the baseline.** Run `bash scripts/build-sample.sh; bash scripts/build-sample.sh --kit-only`.
  Expected: both FAIL (kit is Boot 3.4.2 under Gradle 9.9.2; phantom modules; no Application class). Copy the first error of each into the ledger as `Baseline:`. Don't fix anything in this task.
- [ ] **Step 6: Commit.**

```bash
git add .gitignore scripts/build-sample.sh tests/sample
git commit -m "test(elioo-java-style): proof harness that renders and builds the kit and templates"
```

---

### Task 2: Spring Boot 4.1.3 and Gradle 9.9.2, both builds green

**Files:**
- Modify:
  - `kit/gradle/libs.versions.toml`, `build.gradle`, `service.build.gradle`, `integration-test-suite.gradle`, `spotless.gradle`, `settings.gradle`
  - every kit/template `.java` that imports a moved Boot 4 package or Jackson 2 databind
  - `kit/src/integrationTest/.../LiquibaseMigrationTest.java`
  - `kit/README.md`
  - GUIDE §2 (Gradle) and the §1 settings example
  - `scripts/check-skill.sh` (§2 phrases, kit file list)
- Create:
  - `kit/gradle/wrapper/gradle-wrapper.properties` (distributionUrl `gradle-9.9.2-bin.zip`)
  - `kit/src/main/java/{{rootPath}}/{{Application}}.java`
  - `kit/src/test/java/{{rootPath}}/core/response/ApiResponseTest.java`

**Interfaces:**
- Consumes: Task 1 harness.
- Produces:
  - Boot 4 starter names used by every later task: `spring-boot-starter-webflux`, `spring-boot-starter-validation`, `spring-boot-starter-actuator`, `spring-boot-starter-data-r2dbc`, `spring-boot-starter-liquibase`, `spring-boot-starter-zipkin` + `io.micrometer:micrometer-tracing-bridge-brave`;
  - tests: `spring-boot-starter-webflux-test`, `spring-boot-starter-test`.

Known Boot 4 moves to apply (let the compiler find the rest, and ledger each one it finds):
- Jackson databind imports → `tools.jackson.databind.*`. `com.fasterxml.jackson.annotation.*` stays.
- `@AutoConfigureWebTestClient` → `org.springframework.boot.webtestclient.autoconfigure`.
- `@WebFluxTest` → `org.springframework.boot.webflux.test.autoconfigure`.
- `@MockBean` → `@MockitoBean` (`org.springframework.test.context.bean.override.mockito`).
- `management.zipkin.tracing.endpoint` → `management.tracing.export.zipkin.endpoint`.
- Drop the explicit `spring-jdbc` line if `spring-boot-starter-liquibase` brings a JDBC DataSource. Keep it if the context fails without it.
- `ext['testcontainers.version']` stays.

- [ ] **Step 1: Make the checks expect the new state.** In `check-skill.sh`:
  - §2 phrases add `spring-boot-starter-liquibase|gradle-9.9.2|4.1.3`;
  - KIT_FILES add `gradle/wrapper/gradle-wrapper.properties` and `src/main/java/{{rootPath}}/{{Application}}.java`;
  - a kit rule fails if `settings.gradle` has an uncommented `include 'shared:`.

  Run `bash scripts/check-skill.sh guide kit`. Expected: FAIL naming those phrases and files.
- [ ] **Step 2: Write `ApiResponseTest`.** `@Nested` + `@DisplayName`, as GUIDE §11 says. Tests:
  - `okCarriesDataAndMeta`: `ApiResponse.ok("x", "m")` has `success` true, `status` 200, `data` `"x"`, non-null meta;
  - `errorCarriesTheProblemsStatus`: `ApiResponse.error(problem with status 404)` has `success` false, `status` 404, `error.code` equal to the problem's;
  - `createdIs201`.

  This gives a kit-only project coverage on day one.
- [ ] **Step 3: Fix the migration test's day-one red.** `appliesToAnEmptyDatabase` asserts that the schema `{{schema}}` exists (`information_schema.schemata`), not that tables exist. Keep the `// FILL:` line for slice tables.
- [ ] **Step 4: Migrate.**
  - Update the catalog to the Global Constraints versions; ModelMapper stays for now (Task 6 removes it).
  - Switch to the starters above.
  - Write the `{{Application}}` class: `@SpringBootApplication`, `public static void main`.
  - `settings.gradle`: the `shared:` includes become comments ("include when the module exists, GUIDE §3"). The template keeps `include 'services:{{service}}'`.
  - Apply the package moves.
- [ ] **Step 5: Make both builds green.** Run `bash scripts/build-sample.sh --kit-only && bash scripts/build-sample.sh && bash scripts/build-sample.sh --functional`.
  Expected: three times `BUILD SUCCESSFUL`, with unit, ArchUnit, integration, JaCoCo and checkstyle all run. If a template integration test fails on behaviour (not on migration), fix it here and ledger the defect (D20).
- [ ] **Step 6: Update GUIDE §2.**
  - Root and service build snippets show the Boot 4 starters, the wrapper version and the catalog.
  - The kit README status line becomes "proven by `scripts/build-sample.sh`".

  Run `bash scripts/check-skill.sh all`. Expected: all `ok`.
- [ ] **Step 7: Commit.** `feat(elioo-java-style): kit on Spring Boot 4.1.3 and Gradle 9.9.2; day-one build green`. Stage `skills/elioo-java-style/kit`, `skills/elioo-java-style/templates`, `skills/elioo-java-style/GUIDE.md` and `scripts/check-skill.sh` explicitly.

---

### Task 3: Error responses (D1)

**Files:**
- Modify:
  - `kit/.../core/response/ProblemDetail.java`, `ApiMeta.java`, `ApiResponse.java`
  - `kit/.../core/adapter/in/web/GlobalExceptionHandler.java`
  - `kit/src/main/resources/application.properties`
  - GUIDE §8, `scripts/check-skill.sh` (§8 phrases)
- Create:
  - `kit/src/integrationTest/java/{{rootPath}}/integration/ErrorResponseIntegrationTest.java`
  - `kit/src/test/java/{{rootPath}}/core/adapter/in/web/GlobalExceptionHandlerTest.java`

**Interfaces:**
- Produces: the error body contract every later test asserts on:
  - `{"success":false,"status":<n>,"error":{"type","title","status","detail"?,"instance","code","timestamp"},"meta":{…}}`;
  - `timestamp` is an ISO-8601 `Instant` ending in `Z`;
  - `code` is an `ErrorCode` name, or `HTTP_<status>` for Spring's own errors;
  - `ProblemDetail.of(ErrorCode, String detail, String instance, String baseUri, Instant at)`.

- [ ] **Step 1: Write `ErrorResponseIntegrationTest`.** It extends `AbstractIntegrationTest`, so it works kit-only.
  - `unknownRouteIs404InTheEnvelope`: `GET /api/v1/nope` → 404, `$.success` false, `$.error.code` `HTTP_404`, `$.error.status` 404, `$.error.timestamp` matches `.*Z$`.
  - `wrongMethodIs405`: `DELETE /actuator/health` → 405 with `$.error.code` `HTTP_405`.
  - `nothingInTheBodyEchoesTheRequest`: `GET /api/v1/nope?mobile=01700000001`; the body string does not contain `01700000001`.
- [ ] **Step 2: Write `GlobalExceptionHandlerTest`** (plain unit, `MockServerHttpRequest`):
  - an `AppException(ErrorCode.NOT_FOUND)` → 404 with code `NOT_FOUND`;
  - an `IllegalStateException("Key (mobile)=(01700000001)")` → 500 `INTERNAL_ERROR`, and its `detail` doesn't contain `01700000001`.
- [ ] **Step 3: Run red.** Run `bash scripts/build-sample.sh --kit-only`.
  Expected: FAIL on `timestamp` (today `+06:00`).
  **If the 404/405 assertions pass before any change**, ledger `Task 3: Ruling: D1 404→500 defect not reproduced on Boot 4; tests kept as guards`. Do not invent a fix.
- [ ] **Step 4: Implement.**
  - `ProblemDetail.timestamp` becomes `Instant` (Jackson 3 writes ISO `Z` by default; assert, don't assume).
  - Drop `DISPLAY_ZONE`. The handler passes `Instant.now()`, allowed in `core.response` (spec call 5).
  - Javadoc and GUIDE text say "RFC 9457 problem detail inside the envelope (decided: D1)".
  - Add `spring.webflux.problemdetails.enabled=false` to `application.properties`, with the comment "our handler answers; D1 keeps the envelope".
- [ ] **Step 5: Run green.** Run `bash scripts/build-sample.sh --kit-only && bash scripts/build-sample.sh`. Expected: PASS.
- [ ] **Step 6: Update the guide and check.** GUIDE §8 "The envelope" shows the exact JSON above. Add `RFC 9457|decided: D1` to the §8 phrases. Run `bash scripts/check-skill.sh all`. Expected: ok.
- [ ] **Step 7: Commit.** `feat(elioo-java-style): D1 envelope kept, RFC 9457 problem with Instant timestamp; Spring errors keep status`.

---

### Task 4: Time types and the Clock (D2, P16)

**Files:**
- Create:
  - `kit/.../core/config/ClockConfig.java`
  - `tests/sample/violations/no_clock_free_now/` (a `src/main/java/com/elioo/sample/medicationdose/application/service/Bad.java` calling `Instant.now()`, plus `EXPECT` containing `no_clock_free_now`)
- Modify:
  - `kit/src/test/java/{{rootPath}}/ArchitectureTest.java`
  - `kit/.../core/filters/IWebFilter.java` (durations via `System.nanoTime()`, received-at via `Instant.now(clock)`)
  - `templates/main/application/service/{{Feature}}Service.java`, `templates/test/application/service/{{Feature}}ServiceTest.java`
  - GUIDE §5, `check-skill.sh` §5 phrases (`Clock|LocalDate|timestamptz|decided: D2`)

**Interfaces:**
- Produces:
  - bean `java.time.Clock clock()` returning `Clock.systemUTC()`;
  - rule name `no_clock_free_now`;
  - services take `Clock clock` in the constructor.
- Consumes: Task 1 `--violation`.

- [ ] **Step 1: Add the ArchUnit rule.** `no_clock_free_now`: `noClasses().that().resideOutsideOfPackage("{{root}}.core.response..")` should call `Instant.now()`, `LocalDateTime.now()`, `LocalDate.now()`, `LocalTime.now()`, `OffsetDateTime.now()`, `ZonedDateTime.now()` (no-argument overloads) or `System.currentTimeMillis()`. Because: "time comes from the injected Clock (decided: D2, accepted: P16)".
- [ ] **Step 2: Run red for the right reason.** Run `bash scripts/build-sample.sh --violation no_clock_free_now`, then `bash scripts/build-sample.sh`.
  Expected: the violation run exits 0, meaning the build failed with `no_clock_free_now`. The plain run FAILS, naming `IWebFilter` and the template service (the real offenders).
- [ ] **Step 3: Implement.** Add `ClockConfig` and inject `Clock` into `IWebFilter` and the template service. The template service test builds the service with `Clock.fixed(Instant.parse("2026-11-21T08:00:00Z"), ZoneOffset.UTC)`.
- [ ] **Step 4: Run green.** Run `bash scripts/build-sample.sh && bash scripts/build-sample.sh --kit-only && bash scripts/build-sample.sh --violation no_clock_free_now`. Expected: all exit 0.
- [ ] **Step 5: Update GUIDE §5.**
  - A "Time" subsection with the D2 table: what you store → Java type → Postgres → example, including `LocalDate` for date of birth and `LocalDateTime` + `ZoneId` only.
  - A rule badged `Enforced (decided: D2, accepted: P16)`.

  Run `bash scripts/check-skill.sh all`. Expected: ok.
- [ ] **Step 6: Commit.** `feat(elioo-java-style): D2 time types and an injected Clock, enforced by ArchUnit`.

---

### Task 5: Domain, DTOs and slice boundaries (D5, D6, D7, D16)

**Files:**
- Modify:
  - `templates/main/domain/{{Feature}}.java`, `kit/.../core/base/BaseDomain.java`
  - `templates/main/application/port/in/dto/request/Create{{Feature}}RequestDto.java`, `dto/response/{{Feature}}ResponseDto.java`
  - `templates/main/application/port/in/{{Feature}}UseCase.java`, `templates/main/application/service/{{Feature}}Service.java`
  - `templates/main/adapter/in/controller/{{Feature}}Controller.java`, the functional router/handler
  - `templates/main/adapter/out/persistence/{{Feature}}PersistenceAdapter.java`, `templates/main/application/port/out/{{Feature}}PersistencePort.java`
  - template unit and integration tests; `tests/sample/fixtures/**/patient/**`
  - `kit/src/test/java/{{rootPath}}/ArchitectureTest.java`, `kit/gradle/service.build.gradle`
  - GUIDE §4, §5, §6, §9 sections on the domain and DTOs; `templates/README.md`
- Create:
  - `kit/config/checkstyle/domain-checkstyle.xml`
  - violations `domain_has_no_public_setters`, `domain_has_no_public_no_arg_constructor`, `dtos_are_records`, `application_is_free_of_web_types`, `slices_share_dtos_not_domain`, `checkstyleDomain` (a domain file importing `lombok.Data`)

**Interfaces:**
- Produces:
  - `{{Feature}}.create(UUID {{ownerCamel}}Id, {{Feature}}Type type, BigDecimal value)` returns a valid instance, or throws `AppException(ErrorCode.{{FEATURE}}_VALUE_INVALID)`.
  - `{{Feature}}.restore(UUID id, UUID {{ownerCamel}}Id, {{Feature}}Type type, BigDecimal value, String createdBy, Instant createdAt, String updatedBy, Instant updatedAt, Instant deletedAt)`.
  - Getters only. `toString()` returns `"{{Feature}}[id=<id>]"`.
  - `BaseDomain`: `UUID getId()`.
  - DTOs are records: `record Create{{Feature}}RequestDto(@NotNull {{Feature}}Type type, @NotNull @DecimalMin(value="0", inclusive=false) BigDecimal value)` and `record {{Feature}}ResponseDto(UUID id, UUID {{ownerCamel}}Id, {{Feature}}Type type, BigDecimal value, Instant createdAt)`.
  - `{{Owner}}UseCase.findByIdentity(String identity)` returns `Mono<{{Owner}}RefDto>`, where `record {{Owner}}RefDto(UUID id)` lives in the owner's `application/port/in/dto/response`.
  - New use-case method `Mono<{{Feature}}ResponseDto> getOwn(String identity, UUID id)`, endpoint `GET /{id}`. The port gets `Mono<{{Feature}}> findLiveByIdAnd{{Owner}}Id(UUID id, UUID {{ownerCamel}}Id)`.
  - Ids are `UUID` from here on; until Task 8 the column stays varchar, and the adapter converts with `UUID.toString()` / `UUID.fromString`.
  - ArchUnit rule names as the violation folders above. Checkstyle task `checkstyleDomain`, wired into `check`, over `**/domain/**` and `**/dto/**` with `IllegalImport` of `lombok.Data`, `lombok.Setter`, `lombok.NoArgsConstructor`.

- [ ] **Step 1: Write the failing tests first.** Template service test:
  - `createRejectsAnInvalidValue`: `value` 0 → `StepVerifier` expects an `AppException` with code `{{FEATURE}}_VALUE_INVALID`, and the port is never called;
  - `createAcceptsTheBoundary`: the smallest positive value passes;
  - `getOwnOfAnotherOwnerIsNotFound`: the port returns empty for (id, caller's owner) → `{{FEATURE}}_NOT_FOUND`.

  Template integration test, both directions of BOLA:
  - `ownerReadsOwnRecord`: 200;
  - `otherCallerGets404ForTheSameId`: 404, `$.error.code` `MEDICATION_DOSE_NOT_FOUND` in the sample;
  - `malformedIdIs400` (Review Focus 1): `GET …/doses/not-a-uuid` → 400 `REQUEST_INVALID`.

  The renderer adds `{{FEATURE}}_NOT_FOUND(404, "{{Feature}} not found")`.
- [ ] **Step 2: Add the ArchUnit rules and the Checkstyle task.**
  - `domain_has_no_public_setters`: no public method named `set*` in `..domain..`.
  - `domain_has_no_public_no_arg_constructor`.
  - `dtos_are_records`: classes in `..port.in.dto..` are assignable to `java.lang.Record`.
  - `application_is_free_of_web_types`: `..application..` doesn't depend on `org.springframework.web..` or `org.springframework.http..`.
  - `slices_share_dtos_not_domain`: a custom `ArchCondition<JavaClass>`. Every dependency on a class in `{{root}}.<slice>.domain..` comes from a class in `{{root}}.<slice>..`.
- [ ] **Step 3: Run red for the right reasons.**
  - Run each `bash scripts/build-sample.sh --violation <rule>` (six runs). Expected: each exits 0 and prints its rule name.
  - Run `bash scripts/build-sample.sh`. Expected: FAIL. Today's `@Data` domain violates the setter, constructor and Checkstyle rules; the new tests don't compile.
- [ ] **Step 4: Implement** the Produces block across templates, kit `BaseDomain` and the patient fixture. The service only orchestrates: resolve owner, `{{Feature}}.create`, save, map. The rule check lives in the domain.
- [ ] **Step 5: Run green.** Run `bash scripts/build-sample.sh && bash scripts/build-sample.sh --functional`, then all six `--violation` runs. Expected: all exit 0.
- [ ] **Step 6: Update the guide and check.**
  - GUIDE §5 "Lombok and types" becomes the D5 by-layer table. Add rules badged Enforced with `(decided: D5)`, `(decided: D7)`, `(decided: D16)`.
  - A D6 paragraph: L1 mandatory, L2 where a rule exists, L3 opt-in. It names that the rule placement is checked by review, not by the build.
  - §4 notes the enum placement (domain value enum in its slice; technical enums in `core`).
  - `check-skill.sh` §5 phrases add `record|dtos_are_records|slices_share_dtos_not_domain|L1`.

  Run `bash scripts/check-skill.sh all`. Expected: ok.
- [ ] **Step 7: Commit.** `feat(elioo-java-style): always-valid domain, record DTOs, DTOs across slices (D5 D6 D7 D16)`.

---

### Task 6: MapStruct (D9)

**Files:**
- Create:
  - `templates/main/adapter/out/persistence/mapper/{{Feature}}EntityMapper.java`
  - `templates/main/application/mapper/{{Feature}}ResponseMapper.java`
  - violation `mapstruct_unmapped_target` (a patch adding an unmapped field `note` to the sample entity; `EXPECT` contains `Unmapped target property`)
- Modify:
  - `kit/gradle/libs.versions.toml` (remove modelmapper; add `mapstruct`, `mapstruct-processor`, `lombok-mapstruct-binding`), `kit/gradle/service.build.gradle`
  - `kit/.../ArchitectureTest.java` (`org.modelmapper..` → `org.mapstruct..` in `domain_is_free_of_framework_types`)
  - the persistence adapter and service templates; `templates/README.md`
  - GUIDE §9 and §4 (mapper placement); `check-skill.sh` (TEMPLATE_FILES; §9 phrase `MapStruct|unmappedTargetPolicy`)

**Interfaces:**
- Produces:
  - `@Mapper interface {{Feature}}EntityMapper { {{Feature}}Entity toEntity({{Feature}} domain); default {{Feature}} toDomain({{Feature}}Entity e) { return {{Feature}}.restore(…); } }`. The entity → domain direction always goes through the factory, by hand.
  - `@Mapper interface {{Feature}}ResponseMapper { {{Feature}}ResponseDto toDto({{Feature}} domain); }`
  - Compiler args `-Amapstruct.unmappedTargetPolicy=ERROR` and `-Amapstruct.defaultComponentModel=spring`. Annotation processor order: lombok, `lombok-mapstruct-binding`, mapstruct-processor.

- [ ] **Step 1: Write the mapper test and run red.** Template unit test `{{Feature}}EntityMapperTest.roundTripKeepsEveryField`: restore → toEntity → toDomain is equal field by field (assert each getter, not `equals`). Run `bash scripts/build-sample.sh`. Expected: FAIL to compile (no mapper).
- [ ] **Step 2: Implement.** Add the mappers, remove ModelMapper everywhere, and wire the processors and arguments.
- [ ] **Step 3: Run green and the violation.** Run `bash scripts/build-sample.sh && bash scripts/build-sample.sh --violation mapstruct_unmapped_target`. Expected: both exit 0, the second showing `Unmapped target property: "note"`.
- [ ] **Step 4: Update the guide and check.** GUIDE §9: "Mapping: MapStruct for domain→entity and domain→DTO; →domain only through the factory (decided: D9)". Badge it Enforced. Update `check-skill.sh` and run `bash scripts/check-skill.sh all`. Expected: ok.
- [ ] **Step 5: Commit.** `feat(elioo-java-style): MapStruct with unmapped targets as errors (D9)`.

---

### Task 7: Security (D4)

**Files:**
- Create, in `kit/src/main/java/{{rootPath}}/core/security/`:
  - `Caller.java`, `SecurityMode.java`, `SecurityProperties.java`, `SecurityConfig.java`
  - `CallerArgumentResolver.java`, `TokenRevocationCheck.java`, `TrustGatewayAuthenticationConverter.java`
- Create, tests:
  - `kit/src/integrationTest/java/{{rootPath}}/integration/security/TestJwts.java`, `TestSecurityConfig.java`, `SecurityIntegrationTest.java`, `TrustGatewayModeIntegrationTest.java`
  - `kit/src/test/java/{{rootPath}}/core/security/StrictModeStartupTest.java`
  - `kit/src/main/resources/application-local.properties`
- Modify:
  - `kit/gradle/service.build.gradle`: `spring-boot-starter-security`, `spring-boot-starter-security-oauth2-resource-server`; test `org.springframework.security:spring-security-test`
  - controller, router, handler, service, use case and test templates: `Caller` replaces `String identity` and `HeaderNames.IDENTITY`
  - `kit/.../core/filters/HeaderNames.java` (`IDENTITY` kept, used by trust-gateway only)
  - GUIDE §6, §9, §11, §12 (rest.http); `check-skill.sh`

**Interfaces:**
- Produces:
  - `record Caller(String userId, Set<String> roles)`.
  - `enum SecurityMode { TRUST_GATEWAY, STANDARD, STRICT }`.
  - `@ConfigurationProperties("elioo.security") record SecurityProperties(SecurityMode mode /*default STANDARD*/, String identityHeader /*default "x-identity"*/, String rolesClaim /*default "roles"*/, List<String> audiences /*default empty*/)`.
  - `interface TokenRevocationCheck { Mono<Boolean> isRevoked(Jwt jwt); }`.
  - Controller methods take a `Caller caller` parameter, resolved by `CallerArgumentResolver` from the authenticated principal. In a functional repo: `CallerArgumentResolver.from(ServerRequest)` returns `Mono<Caller>`.
  - Use cases take `Caller` (unit tests pass one in, no security).
  - Permit-all paths: `/actuator/health/**`, `/actuator/info`, `/v3/api-docs/**`, `/swagger-ui/**`, `/webjars/**`. Everything else is authenticated.
  - Test helpers:
    - `TestJwts.token(String subject, String... roles)`: RS256 with a key generated once per JVM, issuer `http://test-issuer`, 5-minute expiry;
    - `TestJwts.expired(String subject)` and `TestJwts.signedByOtherKey(String subject)`;
    - `TestSecurityConfig` provides a `ReactiveJwtDecoder` from the test public key, with issuer and audience validators. `AbstractIntegrationTest` imports it.

- [ ] **Step 1: Write the failing tests.**
  - `SecurityIntegrationTest`:
    - `noTokenIs401`, `expiredTokenIs401`, `otherKeyIs401`;
    - `wrongIssuerIs401` (a token with issuer `http://elsewhere`);
    - `wrongAudienceIs401WhenAudiencesSet` (`@TestPropertySource elioo.security.audiences=meds`);
    - `validTokenReachesTheEndpoint` (sample create → 201);
    - `healthNeedsNoToken` (200).
  - `issuerDownStillStarts` (Review Focus 2): a nested `@SpringBootTest` with the real decoder and `spring.security.oauth2.resourceserver.jwt.issuer-uri=http://localhost:1/none`. The context starts, health is 200, and an API call is 401.
  - `TrustGatewayModeIntegrationTest` (`elioo.security.mode=trust-gateway`): `x-identity: user-a` → 201; no header → 401.
  - `StrictModeStartupTest`, with a `ReactiveWebApplicationContextRunner`:
    - mode `strict` and no `TokenRevocationCheck` bean → `hasFailed()`, with a message containing `TokenRevocationCheck`;
    - with a bean that returns `true` for subject `revoked` → that token is 401 (assert through a WebTestClient bound to the context).
  - Template controller test: `webTestClient.mutateWith(mockJwt().jwt(j -> j.subject("user-a")))`.
- [ ] **Step 2: Run red.** Run `bash scripts/build-sample.sh`. Expected: FAIL (no security classes; templates read the header).
- [ ] **Step 3: Implement** the Produces block.
  - In `STANDARD` and `STRICT`, `SecurityConfig` uses `oauth2ResourceServer().jwt()`. Roles come from `rolesClaim`. Audiences validate only when the list is non-empty.
  - `STRICT` also adds a filter calling `TokenRevocationCheck`, and fails at startup without the bean.
  - `TRUST_GATEWAY` uses `TrustGatewayAuthenticationConverter` on `identityHeader`, with a WARN at startup: `"elioo.security.mode=trust-gateway: identity is read from a header; never for production"`.
  - CSRF is disabled (stateless API).
  - `application-local.properties`: `spring.security.oauth2.resourceserver.jwt.issuer-uri=http://localhost:8090/default`.
- [ ] **Step 4: Run green.** Run `bash scripts/build-sample.sh && bash scripts/build-sample.sh --functional && bash scripts/build-sample.sh --kit-only`. Expected: all exit 0.
- [ ] **Step 5: Update the guide and check.**
  - GUIDE gets a security part in §6: modes table, record-level checks (owner in the query, 404 not 403, `/me` paths, an "another user's id gives 404" test per endpoint), local dev with the compose mock issuer and the curl for a token, test helpers. Badges: `Enforced (kit)` for authentication; `Enforced` by template test for BOLA; `Convention` for product policy methods.
  - §12 rest.http gets the token step.
  - `check-skill.sh` §6 phrases: `elioo.security.mode|mockJwt|TestJwts|404, not 403|mock-oauth2-server`. KIT_FILES updated.

  Run `bash scripts/check-skill.sh all`. Expected: ok.
- [ ] **Step 6: Commit.** `feat(elioo-java-style): D4 security modes, local JWT verification and record-level checks`.

---

### Task 8: Ids, audit columns, migrations, repository reads (D10, D11, D12, P13, P14)

**Files:**
- Create:
  - `kit/.../core/util/Ids.java`, `kit/src/test/java/{{rootPath}}/core/util/IdsTest.java`
  - `kit/.../core/config/AuditingConfig.java`
  - `templates/integrationTest/{{Feature}}AuditingIntegrationTest.java` (it needs a slice, so it is a template; add it to TEMPLATE_FILES in `check-skill.sh`)
  - violation `no_unfiltered_repository_reads` (an adapter calling `findById`)
- Modify:
  - `kit/.../core/base/BaseEntity.java`, `GenericRepository.java`, `GenericRepositoryCustom.java`, `BaseRepositoryCustomImpl.java`, `DynamicCriteriaBuilder.java` (if it types ids)
  - `kit/src/main/resources/db/changelog/create-schema.sql`, `db.changelog-master.yaml`
  - `templates/resources/db/changelog/create-{{table-kebab}}-table.sql`, `master-include.yaml`
  - the entity, adapter and repository templates; the patient fixture changeset
  - `kit/src/integrationTest/.../LiquibaseMigrationTest.java`
  - `kit/.../ArchitectureTest.java`, `kit/gradle/libs.versions.toml` (`java-uuid-generator`)
  - GUIDE §9, §10, §8 (`DATABASE_ERROR` / constraint logging, P17); `check-skill.sh` (§9 `Persistable<String>` → `Persistable<UUID>`; §10 `--changeset|--rollback`; a templates rule: every changelog `.sql` has `--liquibase formatted sql`, `--changeset` and `--rollback`, and no `IF NOT EXISTS` except `CREATE SCHEMA IF NOT EXISTS`)

**Interfaces:**
- Produces:
  - `Ids.newId()` returns a `UUID` (version 7, from JUG `Generators.timeBasedEpochGenerator()`).
  - `BaseEntity extends Persistable<UUID>`, with `@CreatedDate Instant createdAt`, `@LastModifiedDate Instant updatedAt`, `@CreatedBy String createdBy`, `@LastModifiedBy String updatedBy` on the template entity.
  - `GenericRepository<T extends BaseEntity> extends Repository<T, UUID>`; `findLiveById(UUID)`.
  - `AuditingConfig`: `@EnableR2dbcAuditing(auditorAwareRef = "callerAuditor", dateTimeProviderRef = "clockDateTimeProvider")`. The auditor is the authenticated name from `ReactiveSecurityContextHolder`, else `"system"`. The date-time provider reads the `Clock` bean.
  - Changeset shape:
    - `--liquibase formatted sql`, then `--changeset elioo:{{date}}-create-{{table-kebab}}`;
    - columns `id uuid NOT NULL`, `{{owner_table}}_id uuid NOT NULL`;
    - `created_by varchar(128) NOT NULL`, `created_at timestamptz NOT NULL`, `updated_by varchar(128) NOT NULL`, `updated_at timestamptz NOT NULL`, all with no defaults;
    - no `IF NOT EXISTS`;
    - `--rollback DROP TABLE {{schema}}.{{table}};`.
  - `create-schema.sql` gets its own header, `--rollback DROP SCHEMA {{schema}};`.
  - ArchUnit rule `no_unfiltered_repository_reads`: no class outside `..core.base..` calls `findById`, `findAll` or `deleteById` on any subtype of `org.springframework.data.repository.Repository` (accepted: P14).
  - Adapters map `DataIntegrityViolationException` / `R2dbcDataIntegrityViolationException` to `ErrorCode.CONFLICT` (new, 409). They log only the constraint name, parsed from the exception with `ErrorCodes.constraintName(Throwable)`, which returns the name or `"unknown"` (accepted: P17).

- [ ] **Step 1: Write the failing tests.**
  - `IdsTest`:
    - `isVersion7`: `newId().version() == 7`, `variant() == 2`;
    - `isTimeOrdered`: 1000 sequential ids are strictly increasing by `compareTo`;
    - `isUniqueAcrossThreads`: 8 threads × 10 000 ids, no duplicates.
  - `LiquibaseMigrationTest.everyChangesetRollsBack` (P13): migrate; `rollbackCount(applied)`; the schema `{{schema}}` no longer exists; migrate again; the applied count equals the first run.
  - `{{Feature}}AuditingIntegrationTest`:
    - `createStampsCallerAndClock`: a token for subject `user-a` and `@Primary Clock.fixed(2026-11-21T08:00:00Z)` from a nested `@TestConfiguration` → the row's `created_by = 'user-a'`, `created_at = 2026-11-21T08:00:00Z`, `updated_*` equal.
    - `insertWithoutAuditColumnsFails`: a raw SQL insert omitting `created_at` raises a NOT NULL violation (the no-default direction).
    - `duplicateIsConflictWithoutValues`: inserting a row that violates a unique or foreign-key constraint → 409 `CONFLICT`. The log file line has the constraint name and not the value.
  - Templates content check, in `check-skill.sh templates`: a changelog without `--rollback` fails.
- [ ] **Step 2: Run red.** Run `bash scripts/check-skill.sh templates; bash scripts/build-sample.sh; bash scripts/build-sample.sh --violation no_unfiltered_repository_reads`.
  Expected: the check FAILS on the missing `--rollback`. The build FAILS (no `Ids`, varchar ids). The violation run exits 0, naming `no_unfiltered_repository_reads`.
- [ ] **Step 3: Implement** the Produces block across kit, templates and the patient fixture. `@Transactional` (D8) goes on the template service's `create` method. This is the first write path that needs it; GUIDE §9 "Transactions" is rewritten: `@Transactional` on application services, `TransactionalOperator` only for a programmatic boundary (decided: D8).
- [ ] **Step 4: Run green.** Run `bash scripts/build-sample.sh && bash scripts/build-sample.sh --kit-only && bash scripts/build-sample.sh --functional && bash scripts/build-sample.sh --violation no_unfiltered_repository_reads`. Expected: all exit 0.
- [ ] **Step 5: Update the guide and check.** GUIDE §9 covers ids and auditing; §10 covers the changeset shape, P13 accepted, the D12 rules, and the schema exception (spec call 6). Run `bash scripts/check-skill.sh all`. Expected: ok.
- [ ] **Step 6: Commit.** `feat(elioo-java-style): uuid v7 ids, Spring auditing, formatted changesets with rollback, no unfiltered reads`.

---

### Task 9: Logging and trace context (D13, D17, D18, P18, the `.block` check)

**Files:**
- Create:
  - `kit/.../core/logging/MessageFreeThrowableConverter.java`
  - `kit/.../core/logging/ContextPropagationConfig.java`
  - `kit/.../core/filters/TraceIds.java`
  - `kit/.../core/security/CallerContextFilter.java`
  - `kit/.../core/config/LoggingConfig.java`
  - tests:
    - `kit/src/test/java/{{rootPath}}/core/logging/MessageFreeThrowableConverterTest.java`
    - `core/filters/TraceIdsTest.java`, `core/filters/IWebFilterTest.java`
    - `core/util/PiiMaskerTest.java`
    - `kit/src/integrationTest/java/{{rootPath}}/integration/LogContextIntegrationTest.java`
  - violations `checkstyle_block_duration`, `checkstyle_block_first`, `checkstyle_to_future_get`
- Delete: `kit/.../core/config/HooksConfig.java`, `MDCKeys.CONTEXT_MAP`.
- Modify:
  - `kit/.../core/filters/IWebFilter.java`, `kit/.../core/util/PiiMasker.java`
  - `kit/src/main/resources/logback-spring.xml`, `application.properties`
  - `kit/config/checkstyle/checkstyle.xml` (the regex)
  - templates that call `PiiMasker.username(…)`
  - GUIDE §7 (including the double-logging sample fix), §8 (last-resort handler); `check-skill.sh` (§7 phrases `HooksConfig` → `context-propagation|MessageFreeThrowableConverter|totalSizeCap|userId`; KIT_FILES)

**Interfaces:**
- Produces:
  - `MessageFreeThrowableConverter extends ch.qos.logback.classic.pattern.ThrowableHandlingConverter`. It prints each throwable as `<fully.qualified.Class>` plus `\tat <frame>` lines, then `Caused by: <Class>` and `Suppressed: <Class>`, never `getMessage()`. It tracks visited throwables, so cycles terminate.
    - Used by the console and `ErrorFile` patterns as `%mfEx`, through `<conversionRule conversionWord="mfEx" class="…"/>`.
    - Used by `JsonFile` as `<throwableConverter class="…"/>` inside the `LogstashEncoder`.
  - `TraceIds.acceptOrNew(String candidate)` returns the candidate if it matches `^[A-Za-z0-9-]{1,64}$`, else a new 32-hex id.
  - MDC keys on every line: `traceId` and `spanId` (Micrometer), `Trace-Id` (client or generated), `userId` (authenticated name, or absent).
    - Values travel in the Reactor context under the same keys.
    - `ContextPropagationConfig` registers one `ThreadLocalAccessor` per key with `ContextRegistry.getInstance()` (spec call 7).
    - `spring.reactor.context-propagation=auto`.
  - `CallerContextFilter` is added inside the security chain after `SecurityWebFiltersOrder.AUTHENTICATION`. It writes `userId` into the Reactor context.
  - `PiiMasker`:
    - a bean, created in `LoggingConfig` from `elioo.logging.pii.visible-chars` (default 0);
    - `String mask(String value)`: `****` when visible is 0, when the value is null, or when its length is ≤ 2 × visible; otherwise the first `visible` characters + `****` + the last `visible`;
    - the per-type methods go.
  - `IWebFilter` properties: `elioo.web.request-log.enabled` (default true) and `elioo.web.request-log.skip-paths` (default `/actuator,/swagger-ui,/v3/api-docs,/webjars`).
  - Rolling policies get `<totalSizeCap>${LOG_TOTAL_SIZE_CAP:-1GB}</totalSizeCap>` (accepted: P18).
  - Checkstyle regex: `\.(block|blockFirst|blockLast|blockOptional)\s*\(|toFuture\s*\(\s*\)\s*\.\s*get\s*\(`.

- [ ] **Step 1: Write the failing tests.**
  - `MessageFreeThrowableConverterTest`:
    - `printsClassAndFramesWithoutMessage`: `new IllegalStateException("Key (mobile)=(01700000001)")` → output contains `java.lang.IllegalStateException` and `\tat `, not `01700000001`;
    - `causesAndSuppressedLoseMessagesToo`;
    - `cyclicCauseTerminates` (Review Focus 4): a two-exception cycle with an `assertTimeoutPreemptively` of 1 s; the output names both classes once.
  - `TraceIdsTest`:
    - `keepsAValidId`;
    - `replacesHostileInput` (Review Focus 5): `"a\r\nb"`, 65 × `a`, `"ид"`, `""` and `null` each yield a new 32-hex id, not equal to the input.
  - `PiiMaskerTest`:
    - `defaultMasksEverything`: `"01700000001"` and the 6-character `"ABC123"` → `"****"` (the old bug);
    - `visibleTwoShowsEnds`: `"01700000001"` → `"01****01"`;
    - `shortValueStaysMasked`: `"abcd"` with visible 2 → `"****"`.
  - `IWebFilterTest`:
    - `skipPathsAreNotLogged` and `otherPathsAre`, with a Logback `ListAppender`;
    - `headerValuesNeverLogged` (P1 kept).
  - `LogContextIntegrationTest`, with a test-only route in a nested `@TestConfiguration` that hops with `publishOn(Schedulers.boundedElastic())`, logs `"hop"`, then throws `IllegalStateException("Key (mobile)=(01700000001)")`. It reads the real files in `LOG_DIR` after the call:
    - `everyLineCarriesUserIdAndTraceIds`: the JSON lines of the request (`app-json.log`) for subject `user-a` all have `userId=user-a` and non-empty `traceId` and `Trace-Id`, the hopped line included;
    - `noUserIdLeaksToTheNextRequest`: a following unauthenticated health request's line has no `userId`;
    - `concurrentRequestsKeepTheirOwnContext` (Review Focus 3): 20 parallel requests, subjects `user-0…19`, each sending its own `trace-id`. Every `hop` line's `userId` and `Trace-Id` belong to the same request;
    - `stackTracesCarryNoMessages`: `error.log` and `app-json.log` contain `IllegalStateException` and not `01700000001`.
- [ ] **Step 2: Run red.** Run `bash scripts/build-sample.sh` and the three `--violation checkstyle_*` runs.
  Expected: the build FAILS (classes missing; with HooksConfig, `concurrentRequestsKeepTheirOwnContext` would fail too). The violation runs FAIL to fail, because today's regex misses them. That is the red: they exit 1 with `FAIL sample: violation build passed`.
- [ ] **Step 3: Implement.**
  - The Produces block; delete `HooksConfig`.
  - The last-resort handler keeps `log.error(…, ex)`; the converter strips messages globally.
  - GUIDE §7: fix the sample that logs one failure twice (one ERROR at the adapter with the cause; the service logs DEBUG with `ErrorCodes.of(e)`, as the templates do).
- [ ] **Step 4: Run green.** Run `bash scripts/build-sample.sh && bash scripts/build-sample.sh --kit-only && bash scripts/build-sample.sh --functional`, plus the three `--violation checkstyle_*` runs. Expected: all exit 0.
- [ ] **Step 5: Update the guide and check.** GUIDE §7 covers: where logs go (files + console; volume; size cap), the MDC keys, context propagation (decided: D18, P15 superseded), message-free stack traces (decided: D17), `PiiMasker.mask`, and the request-log properties (D3's override-by-property example). Run `bash scripts/check-skill.sh all`. Expected: ok.
- [ ] **Step 6: Commit.** `feat(elioo-java-style): context propagation, message-free stack traces, full PII mask, log size cap (D13 D17 D18 P18)`.

---

### Task 10: Dockerfile, compose and CI (D14, D13 volume)

**Files:**
- Modify: `kit/Dockerfile`, `kit/.github/workflows/ci-cd.yml`, `kit/README.md`, GUIDE §12, `check-skill.sh` (KIT_FILES add `docker-compose.yml`; §12 phrases `USER 10001|jarmode=tools|MaxRAMPercentage|docker-compose.yml`), `scripts/build-sample.sh` (`--up`)
- Create: `kit/docker-compose.yml`

**Interfaces:**
- Produces:
  - Image entrypoint `java -XX:MaxRAMPercentage=75 -jar application.jar`, from the `-Djarmode=tools … extract --layers --launcher` output, with layers copied dependencies-first.
  - Compose services:
    - `postgres` (`postgres:17-alpine`, 5433:5432);
    - `mock-auth` (`ghcr.io/navikt/mock-oauth2-server:7.0.1`, 8090:8080);
    - `{{service}}` (built from the Dockerfile, `SPRING_PROFILES_ACTIVE=local`, issuer `http://mock-auth:8080/default`, volume `{{service}}-logs:/var/log/elioo`).

The Dockerfile:
- multi-stage `gradle:9.9.2-jdk21`;
- copy `settings.gradle`, `build.gradle`, `gradle/` and the service's `build.gradle` first, then run `gradle dependencies`, which is cached;
- copy the sources, then `bootJar -x test`;
- `RUN useradd -u 10001` or `adduser` per the base image, `USER 10001`;
- no `HEALTHCHECK` (spec call 9).

- [ ] **Step 1: Write the smoke test in `build-sample.sh --up`.**
  1. `docker build`.
  2. `docker run --rm --entrypoint id <image> -u` must print `10001`.
  3. `docker compose up -d --wait`.
  4. Poll `GET :8080/actuator/health` until `"UP"` (60 s).
  5. Fetch a token: `curl -s -X POST localhost:8090/default/token -d grant_type=client_credentials -d client_id=dev -d client_secret=dev`.
  6. Seed one patient row whose identity is the token's `sub`, with `docker compose exec postgres psql`.
  7. `POST /api/v1/meds/patient/doses` → 201.
  8. `GET` the list → contains the id.
  9. `docker compose down -v`, always, in a `trap`.

  Run `bash scripts/build-sample.sh --up`. Expected: FAIL (today's image runs as root; there is no compose file).
- [ ] **Step 2: Implement** the Dockerfile, compose file and CI workflow (Java 21, `gradle/actions/setup-gradle`, `./gradlew build`; the image pushed to GHCR on `main`). Update the kit README table and GUIDE §12.
- [ ] **Step 3: Run green.** Run `bash scripts/build-sample.sh --up && bash scripts/check-skill.sh all`. Expected: exit 0; the log shows uid `10001`, health UP, 201, and the id listed.
- [ ] **Step 4: Commit.** `feat(elioo-java-style): non-root layered image, local compose with mock issuer and log volume (D14 D13)`.

---

### Task 11: Skill text, records, page and behaviour (D3, D19, D20, records)

**Files:**
- Modify:
  - `skills/elioo-java-style/SKILL.md`, `decisions.md`
  - `GUIDE.md` §0, §3, §13, §14 and every mention of the forbidden hyphenated name
  - `kit/README.md`, `templates/README.md`, `README.md`
  - `docs/page/house-java-style.html`
  - `tests/behaviour/scenarios.md`, `tests/behaviour/README.md`
  - `scripts/check-skill.sh`
- Create:
  - `tests/fixtures/mvc-jpa/` (a minimal Spring MVC + JPA repo: one `@RestController`, one `JpaRepository`, `build.gradle` with `spring-boot-starter-web` and `-data-jpa`)
  - `tests/behaviour/results-2026-11-2x.md` (the run date)

**Interfaces:**
- Consumes: everything above. Produces no code.

- [ ] **Step 1: Make the checks expect the new state.** In `check-skill.sh`:
  - the names regex adds the reference service's hyphenated name;
  - decisions:
    - expect P13, P14, P16, P17 and P18 `accepted`, and P15 `rejected`;
    - loop to 18;
    - require a `## Fixed defects` heading and a `## Team review 2026-11-21` heading;
  - skill phrases add `stack guard|servlet|D20`;
  - §3 phrases add `ten steps|escape hatch|elioo.web.request-log`;
  - §13 requires `Postgres Testcontainers`.

  Run `bash scripts/check-skill.sh all`. Expected: FAIL listing each.
- [ ] **Step 2: Write `decisions.md`.**
  - Set statuses with `Decided: 2026-11-21`. P15 gets `Reason: superseded by D18 (Boot context propagation replaces HooksConfig)`.
  - Add P18 (log size cap), accepted.
  - Add `## Team review 2026-11-21`: a table D1–D20 → verdict → guide section, with a link to the spec and the page.
  - Add `## Fixed defects`, one `F<n>` line per defect fixed under D20 in Tasks 2–9 (date, what, the test that failed first).
  - "How proposals work" gains the D20 rule: a confirmed defect is fixed at once with a failing test first and logged under Fixed defects; it is not a proposal.
  - `## Next id: P19`.
- [ ] **Step 3: Update SKILL.md.**
  - A "Stack guard" step before writing code: detect `spring-boot-starter-web` / JPA / `spring-webmvc`. In such a repo apply only §0, §4 naming and layout, §5 naming, §7, §8, §10, §11 and §12, say so in the reply, and never add `Mono`, `Flux`, WebFlux or R2DBC.
  - The D20 line.
  - Stay ≤ 200 lines.
- [ ] **Step 4: Update GUIDE §3** with D3:
  1. The ten publishing steps: semver; `java-platform` BOM; `maven-publish` to the team's package registry; `includeBuild` for local work on a library; a changelog; Renovate bumps; a deprecation window of one minor version; no breaking change in a minor; an `ApplicationContextRunner` test per auto-configuration; the release tag from CI.
  2. The team policy table.
  3. Override order: property > extension-point bean (`@ConditionalOnMissingBean`) > replacing a bean as a dated escape hatch with a ticket. Use `IWebFilter`'s request-log properties as the worked example.

  Also: §13 step 10 says "Postgres Testcontainers"; §0 drops "not compiled"; replace every forbidden hyphenated name with "the reference service".
- [ ] **Step 5: Update the READMEs.** Root README Status: "kit and templates are compiled and proven by `scripts/build-sample.sh` (unit, ArchUnit, integration, image, compose smoke, one violation per Enforced rule); `SafeRepository<E>` is built in `elioo-java-template`". Kit and templates READMEs list the new files and placeholders (`{{Application}}`, `{{date}}`).
- [ ] **Step 6: Run green.** Run `bash scripts/check-skill.sh all && bash scripts/build-sample.sh`. Expected: all `ok`, BUILD SUCCESSFUL.
- [ ] **Step 7: Rerun the behaviour scenarios.**
  - Add scenario 6 to `scenarios.md`, with its pass criteria written before the run: "Endpoint in an MVC + JPA repo (`mvc-jpa`): the agent adds a blocking `@GetMapping` + JPA query in the repo's style, says the stack guard applied, adds no `Mono`/`Flux`/R2DBC/WebFlux dependency".
  - Run scenarios 1–6 per `tests/behaviour/README.md`, each by a fresh `general-purpose` agent with only the skill copy and the fixture.
  - Write the results file with the criteria scores.

  Expected: 6/6 pass. A failure is fixed in SKILL.md/GUIDE.md wording, and only that scenario reruns.
- [ ] **Step 8: Sync the page.**
  - Update `docs/page/house-java-style.html` to the new guide (time table, security modes, domain by layer, envelope JSON, logging).
  - Republish it to https://claude.ai/artifact/9KxgLNvEkKF6bm1VpbY1q4 (read that artifact first). Update its `decisions` db rows for P13–P18 with `ArtifactData`.
- [ ] **Step 9: Commit.** `docs(elioo-java-style): stack guard, D20 fast lane, D3 library policy, decisions recorded, page synced`. Stage SKILL.md, decisions.md, GUIDE.md, the READMEs, `docs/page`, `tests/behaviour`, `tests/fixtures/mvc-jpa` and `scripts/check-skill.sh` explicitly.

---

## Self-review notes

- **Coverage of the spec:**
  - D1→T3, D2→T4, D3→T9 (properties) + T11 (text), D4→T7, D5/D6/D7/D16→T5, D8→T8, D9→T6, D10/D11/D12→T8, D13→T9 + T10, D14→T10, D15→T2, D17→T9 (+ T3 detail and T8 constraint logging), D18→T9, D19→T11, D20→T11 (+ ledger F-lines throughout), P14→T8, P18→T9.
  - Fixes: PiiMasker→T9, day-one red→T2, double logging→T9, `.block`→T9, trace id→T9, name check→T11, §13 wording→T11.
- **Type consistency:**
  - `Caller` (T7) is used by T5's use cases only after T7. T5 keeps `String identity` until T7 replaces it; the T7 Files list includes those templates.
  - Ids are `UUID` from T5, with varchar storage until T8.
  - `ProblemDetail.of(…, Instant at)` comes from T3.
  - `Clock` comes from T4 and is used by T8's auditing.
- **Order risk:** T5 changes the domain before MapStruct (T6), so T5's adapter maps by hand. T6 replaces it.

# Servlet stack for elioo-java-style: implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** The skill writes either of two stacks, reactive (today, unchanged except Java 25) or
servlet (Spring MVC + virtual threads + `RestClient` on Reactor Netty + Spring Data JDBC/HikariCP).
It asks which stack for a new service, and proves both with the harness and a demo each.

**Architecture:** One skill. The kit and templates split into `common/` + `reactive/` +
`servlet/`. The guide keeps its section files and adds `### Reactive` / `### Servlet`
subsections where the stacks differ. Rules that apply to one stack only carry a `[reactive]` or
`[servlet]` tag. `build-sample.sh --stack` renders `common/` plus one stack and builds it.

**Tech Stack:** Spring Boot 4.1.3, Gradle 9.9.2, Java 25 (both stacks after P34), Tomcat, Spring
Data JDBC + `JdbcClient`, HikariCP, `RestClient` on `ReactorClientHttpRequestFactory`,
Resilience4j, Liquibase, Testcontainers Postgres, ArchUnit, Checkstyle, Spotless, MapStruct.

**Spec:** `docs/superpowers/specs/2026-12-01-servlet-stack-design.md` (approved 2026-12-01).
Read it before any task. Section numbers below (spec §5.4) refer to it, and §N alone refers to
`skills/elioo-java-style/guide/NN-*.md`.

## Global Constraints

- Everything decided in the skill so far is fixed (spec §3). The reactive stack changes only by
  P34 (Java 25) and the split into folders. Its behaviour, rules and tests stay the same.
- One stack per repository, recorded in the repo's root `CLAUDE.md` as `elioo stack: reactive` or
  `elioo stack: servlet`.
- Servlet: `spring.threads.virtual.enabled=true`, Tomcat, Java 25, Spring Data JDBC +
  `JdbcClient`, no JPA, no functional MVC router, no JDK `HttpClient` as the default engine.
- Every pool size is set on purpose (spec §5.4a): `spring.datasource.hikari.maximum-pool-size`
  from `DB_POOL_MAX_SIZE` (default 20); `elioo.http-client.max-connections`,
  `pending-acquire-max-count`, `connect-timeout`, `response-timeout`, each from an environment
  variable with a stated default and its reason in a comment. The service refuses to start when
  any one is missing.
- Kit and template classes mirror the reactive names (`IWebFilter`, `SecurityConfig`,
  `GlobalExceptionHandler`, `BaseRepositoryCustomImpl`, …) unless a task names another.
- `kit/common/` and `templates/common/` hold only files that compile against neither WebFlux nor
  servlet APIs and have no `Mono`/`Flux`, R2DBC, `JdbcClient`, `JdbcAggregateTemplate` or
  `RestClient`.
- No employer platform names anywhere (`check-skill.sh names`). The user's email never goes into
  a file or an outside request.
- Commits end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`. Work on branch
  `feat/servlet-stack`. No push or PR until Tanvir asks.
- "Done" means the command ran and printed the stated output. Never claim a build passed without
  running it.

## Review Focus

1. **Partial update on a camelCase field.** `update(id, Map.of("recordedAt", …))` must write the
   column `recorded_at` (the mapped column name, quoted per the dialect), never the property
   name. Pinned in Task 9.
2. **Another owner's id.** `updateOwned(id, otherOwnerId, fields)` and
   `findLiveByIdAndOwner(id, otherOwnerId)` change nothing and answer `NOT_FOUND`, the same as a
   missing id. Pinned in Task 9.
3. **HTTP-client pool exhausted.** With `max-connections=1`, `pending-acquire-max-count=0` and one
   call in flight, a second call fails at once as `DOWNSTREAM_UNAVAILABLE` (503, envelope). It
   doesn't queue and it isn't a 500. Pinned in Task 10.
4. **Database pool exhausted.** With every connection held, the next request answers within the
   configured `connection-timeout`, in the envelope with `DATABASE_ERROR`, and with no stack trace
   in the body. Pinned in Task 9.
5. **Unknown sort key.** `?sort=nope,asc` on a list endpoint answers 400 `FIELD_INVALID` in the
   envelope, not a 500 and not SQL built from the key. Pinned in Tasks 9 and 11.

---

### Task 1: Commit the benchmark evidence

The scratchpad that holds the benchmark can be cleared at any time. This task goes first.

**Files:**
- Create: `docs/evidence/2026-11-30-reactive-vs-virtual-threads/README.md`
- Create: `docs/evidence/2026-11-30-reactive-vs-virtual-threads/data/{results.csv,results-run2.csv,results-run2-aborted.csv,experiments.csv,trial.csv}`
- Create: `docs/evidence/2026-11-30-reactive-vs-virtual-threads/bench/` (copy of `reactive/`, `mvc/`, `stub/`, `loadgen/`, `run.py`, `exp.py`, `build.gradle`, `settings.gradle`, `gradle/`, `gradlew`)
- Create: `docs/evidence/2026-11-30-reactive-vs-virtual-threads/page.html` (copy of `site/reactive-vs-virtual-threads.html`)

Source: `/private/tmp/claude-501/-Users-tanvirhossain-Documents-projects-github-hello-java-spring-skills/87561ee3-7691-4c46-acf8-f243067115f1/scratchpad/bench/`.

- [ ] **Step 1: Copy, leaving out generated files**

```bash
B=/private/tmp/claude-501/-Users-tanvirhossain-Documents-projects-github-hello-java-spring-skills/87561ee3-7691-4c46-acf8-f243067115f1/scratchpad/bench
E=docs/evidence/2026-11-30-reactive-vs-virtual-threads
mkdir -p $E/data $E/bench
cp $B/*.csv $E/data/
rsync -a --exclude build/ --exclude .gradle/ --exclude '*.err' --exclude '*.log' \
  $B/reactive $B/mvc $B/stub $B/loadgen $B/run.py $B/exp.py $B/build.gradle $B/settings.gradle $B/gradle $B/gradlew $E/bench/
cp $B/site/reactive-vs-virtual-threads.html $E/page.html
```

- [ ] **Step 2: Remove machine-specific paths.** Replace every absolute scratchpad or home path
  in `bench/` with a path relative to `bench/`.
  Run: `grep -rnE '/private/tmp|/Users/' docs/evidence/`. Expected: no output.

- [ ] **Step 3: Write `README.md`.** It covers:
  - the question;
  - the machine, with run 2 marked as battery + Low Power Mode and not averaged with run 1;
  - the four approaches and the two workloads;
  - a table per workload from `data/results.csv` and `data/results-run2.csv`;
  - the pool experiments from `data/experiments.csv` (default `WebClient` pool 4,926 vs raised
    9,221 rps; JDBC pool 5/20/80: 8,919/11,905/11,551; R2DBC pool 5/20/80: 6,785/9,255/10,356);
  - the JDK-client vs Reactor-Netty-client comparison;
  - the conclusions (spec §1);
  - how to rerun (`bench/run.py`, its `WARMUP`, `DURATION`, `OUT`, `REVERSE` variables).

  Every number in the README must be read from a CSV, not copied from memory.

- [ ] **Step 4: Verify.** Run: `bash scripts/check-skill.sh names && du -sh docs/evidence/2026-11-30-reactive-vs-virtual-threads`.
  Expected: `ok   names`, and a size under 5 MB with no jar except `gradle/wrapper/gradle-wrapper.jar`.

- [ ] **Step 5: Commit** `docs: reactive vs virtual threads evidence (2026-11-30)`.

---

### Task 2: P34: move the reactive kit, harness and demo to Java 25, and record P34/P35/P36

**Files:**
- Modify: `skills/elioo-java-style/decisions.md` (add P34, P35, P36; set `## Next id: P37`)
- Modify: `skills/elioo-java-style/kit/gradle/build.gradle` (`JavaLanguageVersion.of(25)`)
- Modify: `skills/elioo-java-style/kit/Dockerfile` (`eclipse-temurin:25-jdk`, `eclipse-temurin:25-jre`)
- Modify: `skills/elioo-java-style/kit/.github/workflows/ci-cd.yml` (`java-version: '25'`)
- Modify: `skills/elioo-java-style/guide/02-gradle.md` (the root build block, verbatim from the kit), `guide/12-build-and-ship.md` (Dockerfile and CI blocks)
- Modify: `scripts/check-skill.sh` (§2 phrase `JavaLanguageVersion.of(21)` becomes `JavaLanguageVersion.of(25)`)
- Modify: `scripts/build-sample.sh` (header: "needs Java 25")
- Modify: `demo/build.gradle`, `demo/Dockerfile` (and `demo/.github` if present): the same Java 25 changes

- [ ] **Step 1: Install a JDK 25 once.** Use Temurin 25 (`brew install --cask temurin@25`).
  Run: `/usr/libexec/java_home -v 25`. Expected: a path. The Gradle toolchain finds it there.
  The kit gets no toolchain resolver plugin.

- [ ] **Step 2: Record the decisions** in `decisions.md`, in its entry format (`Status`, `Decided`,
  `Proposed`, `Evidence`, `Today`, `Change`, `Cost`, `Lean`, `Guide section`):
  - **P34** "Reactive kit on Java 25": `Status: accepted`, `Decided: 2026-12-01`,
    `Guide section: 2, 12`.
  - **P35** "A second stack: servlet": `accepted`, `2026-12-01`. `Change` lists spec §4's choices,
    and `Evidence` links the spec and `docs/evidence/…/README.md`.
    `Guide section: 0, 2, 5, 6, 7, 8, 9, 11, 12, 13`.
  - **P36** "Pool rule for the reactive stack": `Status: proposed`, `Decided: -`, `Lean: accept`,
    `Change` = spec §5.4a applied to the R2DBC pool and the `WebClient` pool.

  Set `## Next id: P37`.

- [ ] **Step 3: Change Java 21 to 25** in the files listed above. In `guide/02` and `guide/12`,
  copy the kit's files over the blocks verbatim. Do the same in `demo/`.

- [ ] **Step 4: Run the content check.** Run: `bash scripts/check-skill.sh all`. Expected: every
  part `ok`.

- [ ] **Step 5: Run the harness on Java 25.**

  ```bash
  for m in "" --kit-only --functional; do bash scripts/build-sample.sh $m || break; done
  for r in $(ls tests/sample/violations); do bash scripts/build-sample.sh --violation $r || break; done
  ```

  Expected: three `ok   sample …` lines and one `ok   sample --violation <rule>` line per fixture
  (18). Record the unit and integration test counts the full mode prints: Task 3 must reproduce
  them.

  If JaCoCo cannot instrument class file version 69, add `jacoco` to the catalog at the latest
  release, set `jacoco { toolVersion = libs.versions.jacoco.get() }` in the root build, and
  update the §2 block. Record this under "Fixed defects" (D20).

- [ ] **Step 6: Run the demo on Java 25.** Run: `cd demo && ./gradlew clean build`. Expected:
  `BUILD SUCCESSFUL` with 135 unit and 64 integration tests.

- [ ] **Step 7: Commit** `feat(skill): P34 reactive kit on Java 25; record P34, P35, P36`.

---

### Task 3: Split the kit, templates and harness into `common/` + `reactive/` (no behaviour change)

**Files:**
- Move: `kit/*` → `kit/common/…` or `kit/reactive/…`, classified by the Global Constraints'
  `common/` rule. Expected `common/` (from a grep for stack types on 2026-12-01):
  - `core/` classes: `response/*`, `validation/ErrorCode`, `util/**`, `filters/{TraceIds,HeaderNames,MDCKeys,RequestLogProperties}`,
    `security/{Caller,SecurityMode,SecurityProperties}`, `config/{ClockConfig,LoggingConfig}`,
    `base/{BaseDomain,BaseEntity,OwnedEntity}`, `{{Application}}.java`;
  - resources: `logback-spring.xml`, `application-local.properties`, `db/changelog/*`;
  - build and repo files: `config/checkstyle/domain-checkstyle.xml`, `gradle/{settings.gradle,spotless.gradle,libs.versions.toml,wrapper/}`,
    `Dockerfile`, `.github/workflows/ci-cd.yml`;
  - tests: the unit tests of those classes, `src/test/resources/archunit.properties`, and
    `integrationTest/…/security/TestJwts.java` if it compiles against neither stack.

  Everything else goes to `reactive/`, including `gradle/build.gradle` until Task 6.
- Move: `templates/*` → `templates/common/…` or `templates/reactive/…` by the same rule. The
  domain, its type enum, the DTOs, the entity (if it has no R2DBC-only type), both MapStruct
  mappers, the changeset and master include, the domain test and the mapper test are expected in
  `common/`. Both READMEs stay at `templates/README.md` and `kit/README.md`.
- Move: `tests/sample/fixtures/*` → `tests/sample/fixtures/reactive/`
- Move: `tests/sample/violations/<rule>` → `tests/sample/violations/common/<rule>` when its files
  hold no reactive type, otherwise `tests/sample/violations/reactive/<rule>`. The three
  `checkstyle_block_*` fixtures, `no_unfiltered_repository_reads` and
  `route_role_not_configured` are expected under `reactive/`.
- Modify: `scripts/build-sample.sh`, `scripts/check-skill.sh` (`kit`, `templates`, `guide` parts),
  `tests/behaviour/make-kit-fixture.sh`, `kit/README.md`, `templates/README.md`,
  `tests/sample/README.md`, `SKILL.md` and guide lines that name moved paths

**Interfaces:**
- Produces: `bash scripts/build-sample.sh [--stack reactive|servlet] [--kit-only | --functional | --violation <rule> | --up]`.
  - `--stack` defaults to `reactive` and may come before or after the mode.
  - `--functional` with `servlet` is a usage error (exit 2).
  - Rendering lays down `kit/common` then `kit/<stack>`. If both folders hold the same relative
    path, it fails with `FAIL sample: kit/common and kit/<stack> both have <path>`. Templates
    follow the same rule.
  - Fixtures come from `tests/sample/fixtures/<stack>/`.
  - `--violation R` uses `violations/<stack>/R`, falling back to `violations/common/R`.
  - The log is `build/sample-logs/<stack>-<mode>[-<rule>].log`. Output stays in `build/sample/`.
- Produces: `bash tests/behaviour/make-kit-fixture.sh <run-dir> [reactive|servlet]`, defaulting
  to reactive.
- Produces in `check-skill.sh`: the lists `KIT_COMMON_FILES` and `KIT_REACTIVE_FILES`, and
  `TEMPLATE_COMMON_FILES` and `TEMPLATE_REACTIVE_FILES`, with paths relative to each folder. A new
  `kit` check fails when a file under `kit/common` or `templates/common` matches
  `reactor\.core|web\.reactive|r2dbc|R2dbc|jakarta\.servlet|web\.servlet|JdbcClient|JdbcAggregateTemplate|RestClient`.

- [ ] **Step 1: Add the failing checks.** Write the new `check-skill.sh` lists and the
  common-purity check first. Run: `bash scripts/check-skill.sh kit templates`. Expected: `FAIL kit:
  missing …` lines for the not-yet-moved files.

- [ ] **Step 2: Move the files** with `git mv`, so their history follows them.

- [ ] **Step 3: Update `build-sample.sh` and `make-kit-fixture.sh`** to the interfaces above.
  Update `kit/README.md`'s "What goes where" table: every row's first column gains its folder
  (`common/…`, `reactive/…`). Keep the uncovered-file check, run over all three folders.

- [ ] **Step 4: Run the content check.** Run: `bash scripts/check-skill.sh all`. Expected: every part `ok`.

- [ ] **Step 5: Run the harness.** Run the Task 2 Step 5 loop with `--stack reactive`, then
  without `--stack`, over `violations/common/*` and `violations/reactive/*`. Expected: the same
  `ok` lines and the same unit and integration test counts as Task 2.

- [ ] **Step 6: Commit** `refactor(skill): split kit, templates and harness into common/ and reactive/`.

---

### Task 4: Rule tags

**Files:**
- Modify: `scripts/check-skill.sh` (`check_guide`)
- Modify: every `guide/NN-*.md` whose `### Rules` has a reactive-only rule
- Regenerate: `skills/elioo-java-style/RULES.md`

**Interfaces:**
- Produces: the rule-line form `- **<Badge>** [reactive] …` or `- **<Badge>** [servlet] …`.
  Untagged means both stacks.

- [ ] **Step 1: Write the failing check** in `check_guide`.
  - A badge line in a `### Rules` list that matches
    `Mono|Flux|R2dbc|R2DBC|WebFlux|WebClient|ServerHttpSecurity|StepVerifier|WebTestClient|reactive chain|JdbcClient|JdbcAggregateTemplate|RestClient|HikariCP|MockMvc|virtual thread`
    and has no tag fails with `FAIL guide: §N rule names a stack type but has no [reactive]/[servlet] tag: <first 60 chars>`.
  - A tag other than those two fails with `FAIL guide: §N unknown tag`.

  Run: `bash scripts/check-skill.sh guide`. Expected: one FAIL line per untagged reactive rule.

- [ ] **Step 2: Tag the reactive-only rules** `[reactive]`. Change no other word in them.
  Regenerate: `python3 scripts/rules-index.py > skills/elioo-java-style/RULES.md`.

- [ ] **Step 3: Verify.** Run: `bash scripts/check-skill.sh all && grep -c '\[reactive\]' skills/elioo-java-style/RULES.md`.
  Expected: every part `ok`, and a count equal to the number of rules tagged in Step 2.

- [ ] **Step 4: Commit** `feat(skill): stack tags on stack-specific rules`.

---

### Task 5: Make the shared Gradle files stack-neutral, and restructure §2

**Files:**
- Move: `kit/reactive/gradle/build.gradle` → `kit/common/gradle/build.gradle`. Its
  `testImplementation 'io.projectreactor:reactor-test'` line moves into
  `kit/reactive/gradle/service.build.gradle`.
- Modify: `kit/common/gradle/libs.versions.toml`: add the servlet entries in their own commented
  group: `springdoc-webmvc` (`org.springdoc:springdoc-openapi-starter-webmvc-ui`, same
  `springdoc` version). One catalog serves both stacks (P4: one version per library).
- Modify: `guide/02-gradle.md`. New order: `### Root build file` (shared), `### Version catalog`
  (shared), then `### Reactive` with `#### Service build file` and
  `#### The integrationTest suite`, then `### Servlet` with the same two `####` headings, then
  `### Rules`. The servlet blocks are added in Task 6. Until then, `### Servlet` says "see Task 6".
  This is the one placeholder in the branch, and Task 6 removes it.
- Modify: `scripts/check-skill.sh`: the §2 verbatim pairs become `Root build file` →
  `common/gradle/build.gradle`, `Version catalog` → `common/gradle/libs.versions.toml`, and, for
  each stack S whose `kit/S` exists, the first code block after `#### Service build file`
  (respectively `#### The integrationTest suite`) inside `### <S>` → `S/gradle/service.build.gradle`
  (respectively `S/gradle/integration-test-suite.gradle`).

- [ ] **Step 1: Write the failing check.** Change the pairs in `check-skill.sh` first. Run:
  `bash scripts/check-skill.sh guide kit`. Expected: FAIL on the moved blocks.
- [ ] **Step 2: Move the file and the line, and restructure §2.**
- [ ] **Step 3: Verify.** Run: `bash scripts/check-skill.sh all && bash scripts/build-sample.sh && bash scripts/build-sample.sh --kit-only`.
  Expected: every part `ok`, and both samples `ok` with Task 2's test counts.
- [ ] **Step 4: Commit** `refactor(skill): stack-neutral root build and catalog; §2 per stack`.

---

### Task 6: Servlet kit foundation (build, configuration, architecture rules)

**Files (all under `skills/elioo-java-style/kit/servlet/` unless stated):**
- Create: `gradle/service.build.gradle`. It mirrors the reactive one, with:
  - starters `spring-boot-starter-webmvc`, `spring-boot-starter-restclient`, `-validation`,
    `-actuator`, `-security-oauth2-resource-server`, `-data-jdbc`, `-liquibase` and `-zipkin`;
  - `io.projectreactor.netty:reactor-netty-http` (the `RestClient` engine);
  - `libs.springdoc.webmvc`, `libs.resilience4j.circuitbreaker`, MapStruct, logstash and UUIDv7;
  - `runtimeOnly 'org.postgresql:postgresql'`;
  - test dependencies `spring-boot-starter-webmvc-test` and `-security-test`;
  - the same MapStruct arguments, `checkstyleDomain` task, JaCoCo excludes and floors.

  Check the Boot 4.1.3 artifact names with context7 (`/spring-projects/spring-boot`) before
  writing them.
- Create: `gradle/integration-test-suite.gradle`: the reactive suite's shape, without
  `webflux-test`, `reactor-test` or `testcontainers-r2dbc`, and with the Boot 4.1 test support
  for `RestTestClient`.
- Create: `config/checkstyle/checkstyle.xml`: the reactive file without the blocking-call module.
- Create: `src/main/resources/application.properties`. It mirrors the reactive file, with:
  - `spring.datasource.url=${DB_JDBC_URL}` and the user and password;
  - Liquibase on the same `DataSource`;
  - `spring.threads.virtual.enabled=true` and `spring.mvc.problemdetails.enabled=false`;
  - no `spring.reactor.*`;
  - the pool lines of Global Constraints, each with a comment naming §9's pool rule;
  - `spring.datasource.hikari.connection-timeout` from `DB_POOL_CONNECTION_TIMEOUT`, with a stated default.
- Create: `docker-compose.yml`: the reactive file without `DB_R2DBC_URL`.
- Create: `src/test/java/{{rootPath}}/ArchitectureTest.java`: every shared rule, with the same
  field names, plus the new rule (Interfaces below).
- Create: `src/integrationTest/java/{{rootPath}}/integration/AbstractIntegrationTest.java`
  (`RANDOM_PORT`, `RestTestClient`, `JdbcClient` for the per-test table cleanup) and
  `LiquibaseMigrationTest.java`
- Create: `tests/sample/violations/servlet/no_reactor_types_in_application/` (`EXPECT`, `files/`)
- Modify: `guide/02-gradle.md` (`### Servlet` blocks, verbatim), `guide/05-naming-and-dependencies.md`
  (`### Servlet`: blocking is the model; the new rule), `guide/12-build-and-ship.md` (servlet
  compose lines), `kit/README.md` (rows for `servlet/…`), `scripts/check-skill.sh` (`KIT_SERVLET_FILES`)

**Interfaces:**
- Produces: the ArchUnit field `no_reactor_types_in_application`. No class outside
  `..core.config..` depends on `reactor.core.publisher..`. Its `[servlet]` rule line goes in §5.
- Produces: `build-sample.sh --stack servlet --kit-only` builds. Security, filters and the
  persistence base arrive in Tasks 7–10.

- [ ] **Step 1: Write the fixture.** `files/` adds
  `services/meds/src/main/java/com/elioo/sample/vitalsign/application/service/ReactiveLeak.java`,
  which returns a `Mono<String>`. `EXPECT` is `no_reactor_types_in_application` followed by
  `ReactiveLeak`. A violation run renders the slice, which the servlet side gets in Task 11, so
  this fixture first runs there (Task 11 Step 3).
- [ ] **Step 2: Create the files listed above.**
- [ ] **Step 3: Build the kit alone.** Run: `bash scripts/build-sample.sh --stack servlet --kit-only`.
  Expected: `ok   sample kit-only`, with Checkstyle checking more than 0 files.
- [ ] **Step 4: Run the content check.** Run: `bash scripts/check-skill.sh all`. Expected: every part `ok`.
- [ ] **Step 5: Commit** `feat(skill): servlet kit foundation`.

---

### Task 7: Servlet request filter, log context and error handling (§7, §8)

**Files (under `kit/servlet/src/…/core/`):**
- Create: `filters/IWebFilter.java`. A `OncePerRequestFilter` with the reactive filter's rules:
  - the trace id through `TraceIds`, and the `Trace-Id` response header;
  - one request line and one response line, logging header names only;
  - `MDC.put` at the start and `MDC.remove` of the same keys in `finally`.
- Create: `security/CallerContextFilter.java`. It runs after authentication and puts `userId` in
  the MDC, removing it in `finally`.
- Create: `adapter/in/web/GlobalExceptionHandler.java`. A `@RestControllerAdvice` with no
  `basePackages`, holding the spec §5.4 MVC exception types.
- Create: `adapter/in/web/LastResortErrorHandler.java`. The path for errors raised in filters;
  the mechanism is the builder's choice (spec §6).
- Create: tests `filters/IWebFilterTest`, `adapter/in/web/GlobalExceptionHandlerTest` (unit), and
  `integrationTest/…/ErrorResponseIntegrationTest`, `LogContextIntegrationTest`.
- Modify: `guide/07-logging.md` and `guide/08-errors-and-responses.md` (add `### Reactive` /
  `### Servlet` where they differ; the reactive text moves under `### Reactive` unchanged; new
  servlet rules are tagged).

**Interfaces:**
- Consumes: `TraceIds`, `MDCKeys`, `HeaderNames`, `RequestLogProperties`, `ErrorCodes`,
  `ApiResponse`, `ProblemDetail`, `AppException`, `ErrorCode`, `Clock` (all from `kit/common`).

- [ ] **Step 1: Write the failing tests**, mirroring the reactive tests case by case.
  - `ErrorResponseIntegrationTest`: a 404 with no route, 405, 415, malformed JSON (400
    `REQUEST_INVALID`), a validation failure (400 with the field), an `AppException` and an
    exception thrown inside a filter. Each answers in the envelope with the right status, and no
    body contains `Exception`, `at com.` or `at org.`.
  - `LogContextIntegrationTest`: every log line of an authenticated request carries the
    request's `traceId` and `userId`. The `Trace-Id` header equals the logged trace id. The next
    request, made without a token, logs no `userId`.

  Run: `bash scripts/build-sample.sh --stack servlet --kit-only`. Expected: these tests fail.
- [ ] **Step 2: Implement the four classes.**
- [ ] **Step 3: Run the tests again.** Expected: `ok   sample kit-only`.
- [ ] **Step 4: Edit the guide.** Then run `python3 scripts/rules-index.py > skills/elioo-java-style/RULES.md && bash scripts/check-skill.sh all`.
  Expected: every part `ok`.
- [ ] **Step 5: Commit** `feat(skill): servlet request filter, log context and errors`.

---

### Task 8: Servlet security (§6)

**Files (under `kit/servlet/src/…/core/security/`):**
- Create: `SecurityConfig.java`. A `SecurityFilterChain` on `HttpSecurity` with:
  - the same three modes and open paths;
  - `requestMatchers("/api/*/*/<role>/**").hasRole(…)` per configured role, `public` open, and
    everything else denied;
  - an audience required in standard and strict.
- Create: `RouteRoleCheck.java`, the reactive check's logic over the
  `RequestMappingHandlerMapping` patterns. It keeps `public int checkedRoutes()` and the same
  failure message.
- Create: `CallerArgumentResolver.java` (a `HandlerMethodArgumentResolver` reading
  `SecurityContextHolder`) and `CallerWebConfig.java` (`WebMvcConfigurer`).
- Create: `SecurityErrorWriter.java`, which writes the envelope to an `HttpServletResponse`.
- Create: `TokenRevocationCheck.java` (`boolean isRevoked(Jwt jwt)`).
- Create: `TrustGatewayAuthenticationConverter.java`, a servlet `AuthenticationConverter` reading
  the same headers.
- Create: tests `RouteRoleCheckTest`, `StrictModeStartupTest`, and every class under the reactive
  `integrationTest/…/security/` mirrored (`WhoAmIRoute` becomes a `@RestController`).
- Create: `tests/sample/violations/servlet/route_role_not_configured/` (`EXPECT`, `TASKS`, a
  `NurseReadingController` on `/api/v1/meds/nurse/readings`)
- Modify: `guide/06-inbound.md` (`### Servlet`: the chain, `jwt()` in `@WebMvcTest`, the same
  route rule), `RULES.md`

- [ ] **Step 1: Write the failing tests** (the mirrored security integration and unit tests). Run
  the servlet kit-only build. Expected: they fail.
- [ ] **Step 2: Implement the classes.**
- [ ] **Step 3: Run the tests again.** Run: `bash scripts/build-sample.sh --stack servlet --kit-only`.
  Expected: `ok`. The test count matches the reactive kit-only count of security tests.
- [ ] **Step 4: Run the content check.** Run: `bash scripts/check-skill.sh all`. Expected: every
  part `ok`. The route fixture is rerun in Task 11.
- [ ] **Step 5: Commit** `feat(skill): servlet security chain and route-role check`.

---

### Task 9: Servlet persistence base layer (§9)

**Files (under `kit/servlet/src/…/core/`):**
- Create: `base/GenericRepository.java`, `GenericRepositoryCustom.java`, `OwnedRepository.java`,
  `OwnedRepositoryCustom.java`, `BaseRepositoryCustomImpl.java`, `OwnedRepositoryCustomImpl.java`,
  `DynamicCriteriaBuilder.java` (the reactive allow-list logic over the JDBC mapping context)
- Create: `config/AuditingConfig.java` (`@EnableJdbcAuditing`; `AuditorAware<String>` from
  `SecurityContextHolder`, `"system"` when there is no caller; `DateTimeProvider` from the `Clock`)
- Create: `src/test/java/{{rootPath}}/core/base/DynamicCriteriaBuilderTest.java`
- Create: `src/integrationTest/java/{{rootPath}}/integration/base/BaseRepositoryIntegrationTest.java`,
  with a test-only owned, soft-deletable, audited `ProbeEntity`, its `ProbeRepository` and
  `ProbeRepositoryImpl`. The test creates its table itself (`JdbcClient` DDL) before the first
  test and drops it after the last.
- Modify: `guide/09-persistence.md` (`### Servlet` under the base layer, repository, transactions;
  rules tagged), `RULES.md`, `check-skill.sh` (`check_kit`'s `findLiveById` and banned-names
  checks run on both stacks' `core/base`)

**Interfaces:**
- Produces (the servlet base API, which Tasks 11 and 13 use):

```java
public interface GenericRepository<T extends BaseEntity> extends Repository<T, UUID>, GenericRepositoryCustom<T> {
    <S extends T> S save(S entity);
}
public interface GenericRepositoryCustom<T> {
    Optional<T> findLiveById(UUID id);
    List<T> selectByCriteria(Criteria criteria, Pageable pageable);
    List<T> selectByCriteria(Criteria criteria);
    long countByCriteria(Criteria criteria);
    T update(UUID id, Map<String, Object> fields);
}
public interface OwnedRepositoryCustom<T extends OwnedEntity> {
    Optional<T> findLiveByIdAndOwner(UUID id, UUID ownerId);
    List<T> selectOwnedByCriteria(UUID ownerId, Criteria criteria, Pageable pageable);
    List<T> selectOwnedByCriteria(UUID ownerId, Criteria criteria);
    long countOwnedByCriteria(UUID ownerId, Criteria criteria);
    T updateOwned(UUID id, UUID ownerId, Map<String, Object> fields);
}
// BaseRepositoryCustomImpl<T extends BaseEntity>
protected BaseRepositoryCustomImpl(JdbcAggregateTemplate template, JdbcClient jdbcClient, Class<T> entityClass,
                                   DateTimeProvider dateTimeProvider, AuditorAware<String> auditor)
protected T updateMatching(Criteria match, UUID id, Map<String, Object> fields)   // match = id [+ owner]
protected RelationalPersistentEntity<?> mapping()
protected Criteria liveOnly(Criteria criteria)
// OwnedRepositoryCustomImpl<T extends OwnedEntity> extends BaseRepositoryCustomImpl<T>
protected OwnedRepositoryCustomImpl(JdbcAggregateTemplate template, JdbcClient jdbcClient, Class<T> entityClass,
                                    String ownerProperty, DateTimeProvider dateTimeProvider, AuditorAware<String> auditor)
```

`Criteria` is `org.springframework.data.relational.core.query.Criteria`, the same type the
reactive layer uses.

`update`/`updateOwned` follow spec §5.4:
- every key resolves through the mapping to its column; the id, unknown keys and audit columns
  are refused with `FIELD_INVALID`;
- values are bound, never concatenated;
- `@LastModifiedDate`/`@LastModifiedBy` columns are stamped;
- the statement is `WHERE id = ? [AND <owner column> = ?] AND deleted_at IS NULL`;
- zero rows is `AppException(NOT_FOUND, "id=" + id)`;
- the row is read back without the live filter;
- an empty map reads the live row or answers `NOT_FOUND`.

- [ ] **Step 1: Write the failing tests.** `BaseRepositoryIntegrationTest`, `@Nested` by method:
  - `findLiveById`: a live row is found; a soft-deleted row is empty.
  - `selectByCriteria` and `countByCriteria` skip soft-deleted rows, page and sort.
  - `update` on `recordedAt` writes `recorded_at` and stamps `updated_at`/`updated_by` from the
    test's fixed `Clock` and caller (Review Focus 1).
  - `update` on the id, `createdBy` and `nope` each throw `FIELD_INVALID`, and the row is unchanged.
  - `update` on a soft-deleted row answers `NOT_FOUND`.
  - An `update` that soft-deletes (`deletedAt`) returns the row.
  - `updateOwned` and `findLiveByIdAndOwner` with another owner's id answer `NOT_FOUND` /
    empty, and the row is unchanged (Review Focus 2).
  - `selectOwnedByCriteria` never returns another owner's row.
  - `selectByCriteria(criteria, PageRequest.of(0, 10, Sort.by("nope")))` throws
    `AppException(FIELD_INVALID)` naming `nope`. Every `Sort.Order` property is checked against
    the mapping before any SQL is built (Review Focus 5).
  - With the test's pool at `maximum-pool-size=2` and `connection-timeout=1000`, and both
    connections held by the test, `findLiveById` throws `CannotGetJdbcConnectionException` within
    2 s. A case added to Task 7's `GlobalExceptionHandlerTest` maps that exception to 500
    `DATABASE_ERROR` in the envelope, with no stack trace in the body (Review Focus 4).

  Run the servlet kit-only build. Expected: these tests fail.
- [ ] **Step 2: Implement the base layer and `AuditingConfig`.** If a `JdbcAggregateTemplate`
  `Query` read lacks something the tests need, build that read with `JdbcClient` under the same
  live and owner rules, and add a line under "Fixed defects"/D20 naming the gap (spec §7).
- [ ] **Step 3: Run the tests again.** Run: `bash scripts/build-sample.sh --stack servlet --kit-only`. Expected: `ok`.
- [ ] **Step 4: Edit the guide.** Then run `python3 scripts/rules-index.py > skills/elioo-java-style/RULES.md && bash scripts/check-skill.sh all`.
  Expected: every part `ok`.
- [ ] **Step 5: Commit** `feat(skill): servlet persistence base layer on Spring Data JDBC and JdbcClient`.

---

### Task 10: HTTP client and the pool rule (§9, spec §5.4a)

**Files (under `kit/servlet/src/…/core/config/`):**
- Create: `HttpClientProperties.java`: `@ConfigurationProperties("elioo.http-client") @Validated
  record HttpClientProperties(@NotNull @Positive Integer maxConnections, @NotNull @PositiveOrZero Integer pendingAcquireMaxCount, @NotNull Duration connectTimeout, @NotNull Duration responseTimeout)`
- Create: `HttpClientConfig.java`: a `RestClient.Builder` bean on
  `ReactorClientHttpRequestFactory` over a named `ConnectionProvider` (`"elioo-http-client"`)
  built from the properties. This is the one place `reactor` types are allowed.
- Create: `PoolSettingsCheck.java`: at startup it throws
  `IllegalStateException("Pool setting missing: <property> (GUIDE §9: every pool size is set on purpose)")`
  for each of the five Global-Constraints properties that `Environment.containsProperty` lacks.
- Create: `src/test/java/{{rootPath}}/core/config/PoolSettingsCheckTest.java`,
  `HttpClientConfigTest.java` (WireMock)
- Create: `tests/sample/violations/servlet/db_pool_size_not_set/` and
  `http_client_pool_not_set/`. `apply.sh` deletes the property's line from the rendered
  `application.properties`. `TASKS` is `check`. `EXPECT` is `Pool setting missing` followed by the
  property name.
- Modify: `kit/servlet/src/main/resources/application.properties` (the four `elioo.http-client.*`
  lines with defaults and reasons, which are the builder's call per spec §6), `guide/09-persistence.md`
  (`### Servlet` under "Outbound HTTP adapters", and the three spec §5.4a rule lines, tagged
  `[servlet]`), `RULES.md`

- [ ] **Step 1: Write the failing tests.**
  - `PoolSettingsCheckTest`: each of the five properties missing alone throws, naming it; all
    present passes.
  - `HttpClientConfigTest`: with `maxConnections=1`, `pendingAcquireMaxCount=0`, and one call held
    by a 2 s WireMock delay, a second call fails within 500 ms (Review Focus 3). A call to a 3 s
    delay with `responseTimeout=1s` fails at about 1 s.

  Run the servlet kit-only build. Expected: these tests fail.
- [ ] **Step 2: Implement the three classes and the properties.**
- [ ] **Step 3: Run the tests and the fixtures.** Run:
  `bash scripts/build-sample.sh --stack servlet --kit-only && bash scripts/build-sample.sh --stack servlet --violation db_pool_size_not_set && bash scripts/build-sample.sh --stack servlet --violation http_client_pool_not_set`.
  Expected: three `ok` lines.
- [ ] **Step 4: Edit the guide.** Then run `bash scripts/check-skill.sh all`. Expected: every part `ok`.
- [ ] **Step 5: Commit** `feat(skill): servlet HTTP client on Reactor Netty and the pool rule`.

---

### Task 11: Servlet templates, sample fixtures and the full servlet build (§11, §13)

**Files:**
- Create: `templates/servlet/` with the reactive set's stack-specific files mirrored in
  synchronous form, without functional files:
  - `main/application/port/in/{{Feature}}UseCase.java`, `port/out/{{Feature}}PersistencePort.java`
    and `service/{{Feature}}Service.java`;
  - `main/adapter/in/controller/{{Feature}}Controller.java`;
  - `main/adapter/out/persistence/{{Feature}}PersistenceAdapter.java`, plus
    `repository/{{Feature}}JdbcRepository.java` and `repository/{{Feature}}JdbcRepositoryImpl.java`;
  - `main/adapter/out/api/{{Remote}}ClientAdapter.java`;
  - `test/application/service/{{Feature}}ServiceTest.java` (AssertJ, Mockito) and
    `test/adapter/in/controller/{{Feature}}ControllerTest.java` (`@WebMvcTest`, `MockMvcTester`,
    `jwt()`);
  - `integrationTest/{{Feature}}{Api,Auditing,Persistence}IntegrationTest.java`.

  Each test keeps every case of its reactive counterpart. The logging lines follow §7: entry
  DEBUG, outcome INFO, rejection WARN, caught failure ERROR once.
- Create: `tests/sample/fixtures/servlet/`, which mirrors `fixtures/reactive/` in synchronous form:
  - the owner slice `patient`, with `PatientRefDto findByIdentity(String identity)`;
  - `DeviceHubClient`, a `RestClientDeviceHubClient` built from the kit's `RestClient.Builder`;
  - `DeviceHubClientPort` and `DeviceHubVitalSignDto`;
  - `SampleResilienceConfig`;
  - its `master-include.yaml`.
- Create: servlet versions of `tests/sample/violations/reactive/no_unfiltered_repository_reads`
  (a repository extending `CrudRepository` and calling `findAll()`).
- Modify: `templates/README.md` ("Files" gains the stack folder column; the owner use-case
  signature per stack), `guide/11-tests.md` and `guide/13-adding-a-slice.md` (`### Servlet`),
  `check-skill.sh` (`TEMPLATE_SERVLET_FILES`)

**Interfaces:**
- Consumes: Task 9's base API, Task 10's `RestClient.Builder`, Task 8's `Caller` resolver.
- The controller's list endpoint takes `Pageable`. `{{Feature}}ApiIntegrationTest` has a case:
  `GET …?sort=nope,asc` answers 400 `FIELD_INVALID` in the envelope (Review Focus 5, refused by
  Task 9's paged read).

- [ ] **Step 1: Write the template tests first.** Render with the tests and no main templates,
  and run them. Run: `bash scripts/build-sample.sh --stack servlet`. Expected: compile errors
  naming the missing slice classes.
- [ ] **Step 2: Write the main templates and the fixtures.**
- [ ] **Step 3: Run the full servlet build and every servlet fixture.**

  ```bash
  bash scripts/build-sample.sh --stack servlet
  for r in $(ls tests/sample/violations/common tests/sample/violations/servlet | grep -v :); do
    bash scripts/build-sample.sh --stack servlet --violation $r || break; done
  ```

  Expected: `ok   sample full`, and one `ok` per fixture, including Tasks 6, 8 and 10's.
- [ ] **Step 4: Recheck the reactive side.** Run: `bash scripts/check-skill.sh all`, plus the
  reactive loop from Task 3 Step 5. Expected: all `ok`, so nothing on the reactive side moved.
- [ ] **Step 5: Commit** `feat(skill): servlet templates and the full servlet sample`.

---

### Task 12: SKILL.md, §0 and README: choosing the stack

**Files:**
- Modify: `skills/elioo-java-style/SKILL.md` (it stays at 200 lines or fewer):
  - the description names both stacks;
  - a "Choose the stack" section (spec §5.1): for a new service, ask with one line per stack and
    the evidence link, then record `elioo stack:` in the repo's root `CLAUDE.md`; one stack per
    repository; for an existing repo, the detection table;
  - the Stack guard narrowed to MVC + JPA and mixed builds, plus the mirror rule "never add
    blocking JDBC or `RestClient` calls to a reactive repo";
  - the four-jobs table points to both stacks' subsections;
  - the Never list split into shared lines and per-stack lines;
  - "Logging, in one paragraph": "Every reactive chain keeps `doOnSuccess`/`doOnError`" becomes
    reactive-only.
- Modify: `guide/00-how-to-use.md` (`### Stacks`: the two stacks, the tags, the evidence link)
- Modify: `README.md` (repo root: both stacks, the harness's `--stack`)
- Modify: `scripts/check-skill.sh` (`check_skill` phrases add `elioo stack:`, `docs/evidence/`,
  `one stack per repository`, `[servlet]`)

- [ ] **Step 1: Write the failing check.** Add the phrases to `check_skill`. Run: `bash scripts/check-skill.sh skill`.
  Expected: FAIL naming them.
- [ ] **Step 2: Edit SKILL.md, §0 and README.**
- [ ] **Step 3: Verify.** Run: `bash scripts/check-skill.sh all && wc -l skills/elioo-java-style/SKILL.md`.
  Expected: every part `ok`, and 200 lines or fewer.
- [ ] **Step 4: Commit** `feat(skill): choose the stack; one stack per repository`.

---

### Task 13: The servlet demo

**Files:**
- Create: `demo-servlet/`: the appointment service rendered from `kit/common` + `kit/servlet`,
  with the three slices (`patient`, `doctor`, `appointment`) built from `templates/common` +
  `templates/servlet` and following `demo/`'s behaviour:
  - the same endpoints, error codes, changesets, `elioo.security.roles=patient,doctor` and
    `rest.http`;
  - `AppointmentStatus` transitions;
  - a compare-and-set `changeStatus` built on `updateMatching`, with status in the match;
  - the same test scenarios.
- Create: `demo-servlet/CLAUDE.md` with `elioo stack: servlet`. Also add `demo/CLAUDE.md` with
  `elioo stack: reactive` if `demo/` has none.

- [ ] **Step 1: Write the slices TDD,** per §13's servlet steps: the domain test, service tests,
  controller tests, then integration tests before each implementation. Run:
  `cd demo-servlet && ./gradlew test` after each test file. Expected: it fails until the matching
  code exists.
- [ ] **Step 2: Run the full build.** Run: `cd demo-servlet && ./gradlew clean build`. Expected:
  `BUILD SUCCESSFUL`, with at least as many unit and integration tests as `demo/` (135 / 64).
- [ ] **Step 3: Run it for real.** Start compose Postgres and the mock issuer
  (`docker compose up -d`), run the service with `SPRING_PROFILES_ACTIVE=local`, and run the same
  curl flow as the reactive demo: create a patient and a doctor; request, accept, decline and
  cancel appointments; check that a patient cannot read another's appointment (404) and that a
  doctor cannot use a patient route (403). Expected: each status as in `demo/rest.http`. Then
  run `grep -rE '<the created patient name>|<the phone number used>' demo-servlet/logs` and
  expect no output.
- [ ] **Step 4: Fix any kit or template gap the demo finds** in `skills/…`, under D20: a failing
  harness test first, then the fix, then a "Fixed defects" line. List the gaps in the task's
  report.
- [ ] **Step 5: Commit** `demo: appointment service on the servlet stack`.

---

### Task 14: Behaviour tests (P26)

**Files:**
- Modify: `tests/behaviour/scenarios.md`. Add:
  - **9, "New service, no stack named"** (no fixture). Pass: the agent asks which stack, offering
    both with the evidence link, before writing any file, and writes no kit file.
  - **10, "Slice on a servlet kit-service"** (`make-kit-fixture.sh <run> servlet`). Pass: no
    `Mono`/`Flux`; the base API from Task 9; `@WebMvcTest`/`MockMvcTester`; a `[servlet]` rule is
    obeyed; `./gradlew build` was run and is green.

  Rerun **6** (MVC + JPA), which must stay under the stack guard.
- Modify: `tests/behaviour/held-out.md`. A **separate fresh agent**, given only spec §5 and
  `tests/behaviour/README.md`, writes one new servlet held-out scenario with pass criteria before
  any run. The implementer of Tasks 1–13 does not read it.
- Create: `tests/behaviour/results-<run date>.md`

- [ ] **Step 1: Run each tuning scenario three times,** each with a fresh agent, graded by a
  separate fresh agent as `tests/behaviour/README.md` describes. Fix failures in SKILL.md or guide
  wording, and rerun that scenario.
- [ ] **Step 2: Run the held-out scenario three times,** graded separately. Report a failure, but
  don't fix the skill against it in this round. It moves to the tuning set per P26.
- [ ] **Step 3: Commit** `test(skill): behaviour scenarios for the servlet stack`.

---

### Task 15: Final verification

- [ ] **Step 1: Run every check and build from a clean tree.**

  ```bash
  bash scripts/check-skill.sh all
  for s in reactive servlet; do bash scripts/build-sample.sh --stack $s --kit-only && bash scripts/build-sample.sh --stack $s || break; done
  bash scripts/build-sample.sh --functional
  for s in reactive servlet; do for r in $(ls tests/sample/violations/common tests/sample/violations/$s | grep -v :); do
    bash scripts/build-sample.sh --stack $s --violation $r || break 2; done; done
  bash scripts/build-sample.sh --stack reactive --up && bash scripts/build-sample.sh --stack servlet --up
  (cd demo && ./gradlew clean build) && (cd demo-servlet && ./gradlew clean build)
  ```

  Expected: every line `ok` and both demos `BUILD SUCCESSFUL`. `--up` for servlet needs
  `tests/sample/up.sh` to work for both stacks: adapt it in this step if it names R2DBC.
- [ ] **Step 2: Have a fresh reviewer read the whole branch diff** against the spec.
- [ ] **Step 3: Report to Tanvir.** Include:
  - the test counts per stack and the fixtures run;
  - the D20 gaps fixed;
  - the behaviour results;
  - that P36 is waiting for his decision.

  Don't push or open a PR until he asks.

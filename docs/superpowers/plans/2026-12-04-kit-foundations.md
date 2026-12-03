# Kit foundations implementation plan

> **Controller ruling (2026-12-04, before execution):** the idempotency spec's demo change is IN
> scope (spec §5.6, "The demos"): before the final verification task, add one task that makes
> booking an appointment idempotent in both demos (`demo/`, `demo-servlet/`: the booking create
> endpoint takes `IdempotencyKey`, the use case claims first and completes last) with an
> integration test per demo that sends the same booking twice with one key and finds one row, and
> extend each demo's existing smoke (if any) the same way. Everything else in this plan stands.


> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** The skill's kit, templates, guide and rules on both stacks gain the accepted foundations
the platform build stands on:
- the five decisions accepted on 2026-12-04 (P36 to P40);
- the auth contract's kit half (roles from a claim path, matched regardless of case; `aud` names
  the system);
- a locking read in the base layer;
- `Idempotency-Key` (P44);
- the cached client (P45, cache half).

**Architecture:**
- **Stack-neutral pieces in `kit/common/`:**
  - the page-size rule and the roles-claim reader;
  - the idempotency key, its fingerprint and its claim result, plus the `idempotency_key`
    changeset;
  - the cache settings;
  - the HTTP-client pool builder, moved out of the servlet kit so the reactive kit can share it.
- **Per stack, in `kit/reactive/` and `kit/servlet/`:**
  - the exception-handler branches;
  - the pool check;
  - the page-size guard;
  - the base-layer reads;
  - the idempotency resolver, store and expiry job;
  - the cached lookup.
- **Around them:**
  - templates mark the create endpoint idempotent and show where a cache goes;
  - guide §6, §8 and §9 (and §2's build blocks) carry the rules;
  - `RULES.md` is regenerated;
  - `decisions.md` records P44 and P45 as accepted and amends D4.

**Tech Stack:**
- Java 25, Spring Boot 4.1.3 (Spring MVC on virtual threads; WebFlux), Gradle 9.9.2;
- Spring Data JDBC with `JdbcClient`; R2DBC with r2dbc-pool 1.0.2;
- Reactor Netty, Jackson 3 (`tools.jackson`), Caffeine (Boot-managed version), Micrometer,
  Resilience4j 2.4.0;
- tests: JUnit 5, AssertJ, Testcontainers (Postgres 16), WireMock, ArchUnit.

The harness is `scripts/build-sample.sh` and `scripts/check-skill.sh`.

**Spec:** read each of these in full before starting. The plan argues from them; where this plan
and a spec differ, ask.
- `skills/elioo-java-style/decisions.md`: P36, P37, P38, P39 (with its 2026-12-04 verdict: 400
  above the cap) and P40;
- `docs/superpowers/specs/2026-12-03-auth-design.md`: §5.2 only, plus the `jwk-set-uri` row of
  §5.1's settings table (guide text only);
- `docs/superpowers/specs/2026-12-04-audit-activity-design.md`: §5.1, the locking read only
  (`findByIdForUpdate`, `findOwnedForUpdate`);
- `docs/superpowers/specs/2026-12-04-idempotency-design.md`: all of it;
- `docs/superpowers/specs/2026-12-04-cached-client-design.md`: all of it. Read models, the other
  half of P45, belong to `docs/superpowers/specs/2026-12-04-messaging-design.md` and a later plan.

In this plan:
- §N means `skills/elioo-java-style/guide/NN-*.md`;
- a bare path under `kit/` or `templates/` is relative to `skills/elioo-java-style/`;
- `<stack>` means both `reactive` and `servlet`.

## Global Constraints

**Scope and branch**
- Branch `feat/kit-foundations` in its own worktree; no push.
- Every commit message ends with the line
  `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.
- Out of scope, and left unchanged:
  - `demo/` and `demo-servlet/`;
  - the audit outbox, recorder and service (only the locking read is in scope);
  - the identity provider's overlay and conformance scripts;
  - read models.
- Nothing under `tests/behaviour/` is opened or changed.

**Names and placeholders**
- No employer, company, client or office product name goes into any file. This includes the
  identity provider's product name: `check-skill.sh names` refuses it in the skill and README. Say
  "the identity provider"; `realm_access.roles` is a claim path and is allowed.
- Kit files use only the placeholders SKILL.md's Kit section already names (`{{root}}`,
  `{{rootPath}}`, `{{service}}`, `{{schema}}`, `{{platform}}`, `{{Application}}`, `{{date}}`,
  `{{role}}`). A new one fails `check-skill.sh kit`.
- `kit/common/` and `templates/common/` hold no stack type. `check-skill.sh kit`'s `STACK_TYPES`
  regex applies: `reactor.core`, `web.reactive`, `R2dbc`, `jakarta.servlet`, `web.servlet`,
  `JdbcClient`, `RestClient`, `Reactive[A-Z]`, and the others it lists.

**Guide and rule text**
- Every guide rule has a badge (**Enforced**, **Enforced (kit)** or **Convention**).
- A rule that names a stack type (`Mono`, `WebClient`, `R2DBC`, `JdbcClient`, `HikariCP`, …) has a
  `[reactive]` or `[servlet]` tag. Every rule a decision brings ends with `(accepted: P<n>)` or
  `(decided: D<n>)`.
- After any guide change, regenerate the rules index:
  `python3 scripts/rules-index.py skills/elioo-java-style/guide > skills/elioo-java-style/RULES.md`.
- §2's "Service build file" and "Version catalog" blocks stay byte-identical to
  `kit/<stack>/gradle/service.build.gradle` and `kit/common/gradle/libs.versions.toml`.
- `SKILL.md` stays at 200 lines or fewer (it is at 200 now): edit lines, do not add them.

**Code hygiene**
- Never `getMessage()` outside `core/util/exception/ErrorCodes.java`.
- Never `.findAll()`, and never `.findById(` outside `BaseRepositoryCustomImpl`.
- Imports in Spotless order.
- Log lines carry ids and codes only, never values (P32, P33). An error detail never echoes a
  submitted value.

**Values pinned by the decisions and specs**
- Page-size cap 100. A `size` above it answers 400 `FIELD_INVALID` with detail
  `Invalid fields: size`. Servlet also sets `spring.data.web.pageable.max-page-size=100`, and the
  reactive resolver has `setMaxPageSize(100)`; both stay as a second net.
- A constrained handler parameter answers 400 `FIELD_INVALID` with detail
  `Invalid fields: <names>`, using the names the client sent and never their values.
- A failure to get a connection or start a transaction answers 500 `DATABASE_ERROR`, logged once
  at ERROR with the exception.
- Pools, on both stacks, are set in `application.properties` from an environment variable with a
  stated default. The service refuses to start without one:
  `Pool setting missing: <property> (GUIDE §9: every pool size is set on purpose)`.
- Roles:
  - read from `elioo.security.roles-claim`, a claim name (`roles`, the default) or a dotted path
    (`realm_access.roles`);
  - a missing path, a non-list value or a middle segment that is not an object means no roles,
    never an error;
  - every role is `strip()`ped and upper-cased with `Locale.ROOT` before `ROLE_` is added, from a
    token and from the trust-gateway roles header alike.
- `Idempotency-Key`:
  - Form: 1–255 characters of `[A-Za-z0-9_-]`.
  - Missing: 400 `FIELD_REQUIRED`, detail `Missing header: Idempotency-Key`.
  - Present but of another form: 400 `FIELD_INVALID`, detail `Invalid header: Idempotency-Key`.
  - Codes: `IDEMPOTENCY_IN_PROGRESS(409, …)` and `IDEMPOTENCY_KEY_REUSED(422, …)`.
  - The claim's `lock_timeout` is `'5s'`, and its `55P03` maps to 409 `IDEMPOTENCY_IN_PROGRESS`.
  - Expiry: `elioo.idempotency.ttl` defaults to `24h`, and keys are deleted in batches of 1 000
    with `FOR UPDATE SKIP LOCKED`.
  - The scope is the caller's subject. The fingerprint is SHA-256 over method, route pattern,
    resolved path variables and the command's canonical JSON.
- Cache:
  - `elioo.cache.<name>.max-size` and `.expire-after-write` must be set, or the service refuses to
    start: `Cache setting missing: elioo.cache.<name>.<property> (GUIDE §9: every cache declares its size and expiry)`;
  - `expire-after-write` is stated as `5m` in the documented lines, and `serve-stale-for` defaults
    to `1h`;
  - errors, not-found and empty results are never cached;
  - stale values are served for transient failures only, counted by `cache.stale.served`.

**Parity, fixed decisions and checks**
- The same request answers the same status and code on both stacks.
- Every fixed decision holds: §4/§5 layering, §6 security, §7 logging, §8 envelope, the §9 pool
  rule, rule tags, D20.
- Every **Enforced** rule added has a violation fixture under `tests/sample/violations/` that
  fails the build.

## Review Focus

1. **A reactive client that disconnects mid-create.** The cancelled chain rolls the transaction
   back, so the key is released, and the retry with the same key runs itself and creates exactly
   one row. Test `cancelledFirstRequestReleasesTheKey` (Task 10).
2. **An `Idempotency-Key` header that is present but empty, 256 characters long, or holds a
   space.** It answers 400 `FIELD_INVALID` naming the header, never 500, and never treats it as
   missing. 255 characters of the allowed set are accepted. Tests in `IdempotencyKeyTest` (Task 8)
   and `malformedKeyIs400` (Tasks 9, 10).
3. **A page `size` of `99999999999` (beyond `int`), `abc` or `-5`.** The first answers 400
   `FIELD_INVALID` naming `size`, never a 500 from a number parse. The others fall back to
   Spring's default (20), as today. Tests `beyondIntRangeIsFieldInvalid` and
   `absentOrNotANumberIsLeftToTheDefault` (Task 4), and `hugeSizeIs400Not500` (Task 4).
4. **A roles claim holding numbers, nulls, nested lists, blanks, `" Doctor "`, or a default
   locale of Turkish.** Non-strings and blanks are skipped, `" Doctor "` becomes `DOCTOR`, and
   `title` becomes `TITLE`, not `TİTLE`. No 500. Test `nonStringItemsSkipped`,
   `whitespaceAndCaseNormalised` and `upperCaseIgnoresTheDefaultLocale` (Task 7).
5. **`findByIdForUpdate` or `findOwnedForUpdate` called outside a transaction.** It is refused
   with an `IllegalStateException` naming the method, never a read that silently holds no lock.
   Test `outsideATransactionIsRefused` (Task 6).

---

### Task 1: P37, a constrained handler parameter answers FIELD_INVALID

**Files:**
- Modify both handlers, `kit/<stack>/src/main/java/{{rootPath}}/core/adapter/in/web/GlobalExceptionHandler.java`.
  Add an `@ExceptionHandler(HandlerMethodValidationException.class)` method:
  - **Reactive:** `Mono<ResponseEntity<ApiResponse<Void>>> handleMethodValidation(HandlerMethodValidationException ex, ServerHttpRequest request)`.
  - **Servlet:** `ResponseEntity<ApiResponse<Void>> handleMethodValidation(HandlerMethodValidationException ex, HttpServletRequest request)`.
  - **Servlet `handleStatus` Javadoc:** drop "a constrained handler parameter: 400".
- Modify `kit/servlet/src/integrationTest/java/{{rootPath}}/integration/ErrorResponseIntegrationTest.java`.
  Rename `constrainedParameterIs400` to `constrainedParameterIsFieldInvalid`, change its
  `@DisplayName`, and add a route `GET BASE + "/named"` taking `@RequestParam("n") @Min(1) int count`.
- Modify `kit/reactive/src/integrationTest/java/{{rootPath}}/integration/ErrorResponseIntegrationTest.java`.
  Add the same two test-only routes, as on the servlet test.
- Modify `guide/08-errors-and-responses.md`:
  - the servlet table: move `HandlerMethodValidationException` out of the `HTTP_<status>` row into
    the `FIELD_INVALID` row;
  - the reactive "Handler types" list: name it;
  - a new rule under `### Rules`.
- Modify `scripts/check-skill.sh`: §8's `guide_phrases` gains `HandlerMethodValidationException`.
- Regenerate `RULES.md`.

**Interfaces:**
- Produces: the detail `"Invalid fields: " + names`, where `names` is the comma-joined, distinct
  list of `ex.getParameterValidationResults()` parameter names. Each name is the one the client
  sent: the `@RequestParam`, `@PathVariable` or `@RequestHeader` name when given, otherwise the
  Java parameter name. The answer is logged like any 4xx through `respond(…)`.

- [ ] **Step 0: Record the baselines.** Before changing anything, run:
  - `bash scripts/check-skill.sh all`;
  - `bash scripts/build-sample.sh`, `--functional` and `--kit-only`;
  - `bash scripts/build-sample.sh --stack servlet` and `--stack servlet --kit-only`.

  After each build, record the test count:
  `find build/sample/services/meds/build/test-results -name '*.xml' | xargs grep -ho '<testcase ' | wc -l`.
  Expected: every command ends `ok …`. Write the five counts into the Task 1 commit message body.
- [ ] **Step 1: Write the failing tests** (both stacks, `ErrorResponseIntegrationTest`):
  - `constrainedParameterIsFieldInvalid`: `GET BASE/counted?count=-7` → 400, `$.error.code` is
    `FIELD_INVALID`, `$.error.detail` is `Invalid fields: count`, and the body does not contain
    `-7`.
  - `constrainedParameterUsesItsRequestName`: `GET BASE/named?n=0` → 400 `FIELD_INVALID`, detail
    `Invalid fields: n`.
- [ ] **Step 2: Run them and see them fail.** Run
  `bash scripts/build-sample.sh --stack servlet --kit-only` and `bash scripts/build-sample.sh --kit-only`.
  Expected: `FAIL sample: build failed (kit-only)`, with the log showing `HTTP_400` where
  `FIELD_INVALID` was expected.
- [ ] **Step 3: Implement both handler methods** and the guide text. The new rule:
  `- **Enforced (kit)** A constrained handler parameter (`@RequestParam @Min(1) int count`) answers 400 `FIELD_INVALID` naming the parameter as the client sent it, never its value (`ErrorResponseIntegrationTest`). (accepted: P37)`
  Regenerate `RULES.md`.
- [ ] **Step 4: Run the checks.** Run both `--kit-only` builds and `bash scripts/check-skill.sh all`.
  Expected: `ok   sample kit-only …` twice, and seven `ok` lines from check-skill.
- [ ] **Step 5: Commit.**

```bash
git add skills/elioo-java-style scripts/check-skill.sh
git commit -m "feat(kit): P37 — a constrained handler parameter answers FIELD_INVALID on both stacks

Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

### Task 2: P38, failing to get a connection or start a transaction answers DATABASE_ERROR

**Files:**
- Modify both `GlobalExceptionHandler.java` files. Add
  `handleDatabaseUnavailable(Exception ex, <request>)` for
  `{DataAccessResourceFailureException.class, CannotCreateTransactionException.class}`; on reactive,
  also for `io.r2dbc.spi.R2dbcTimeoutException`. `CannotGetJdbcConnectionException` is a
  `DataAccessResourceFailureException`. The method:
  - logs `log.error("Database unavailable at {}: {}", path, ErrorCodes.of(ex), ex)` once;
  - answers 500 `DATABASE_ERROR` with no detail, whose text is the code's "Database operation
    failed".
- Modify `kit/servlet/src/test/java/{{rootPath}}/core/adapter/in/web/GlobalExceptionHandlerTest.java`.
  `poolTimeoutIs500WithoutItsTrace` becomes `poolTimeoutIsDatabaseErrorWithoutItsTrace`, and
  `transactionStartFailureIsDatabaseError` is added.
- Modify `kit/reactive/src/test/java/{{rootPath}}/core/adapter/in/web/GlobalExceptionHandlerTest.java`.
  Add `transactionStartFailureIsDatabaseError` and `poolAcquireTimeoutIsDatabaseError`.
- Create `kit/<stack>/src/integrationTest/java/{{rootPath}}/integration/DatabaseUnavailableIntegrationTest.java`
  on both stacks. It holds a nested `@TestComponent` route `GET /api/v1/test/kit-a/db-probe`, which
  calls a nested `@TestComponent` service, plus `GET /api/v1/test/kit-a/db-read`, which reads with
  no transaction:
  - **Servlet:** the service is `@Transactional`, and the read is a `JdbcClient` `select 1`.
  - **Reactive:** the service is `@Transactional` and returns `Mono`, and the read is a
    `DatabaseClient` `select 1`.

  `@DirtiesContext`. The pool is shrunk with `@TestPropertySource`:
  - **Servlet:** `spring.datasource.hikari.maximum-pool-size=2`,
    `spring.datasource.hikari.connection-timeout=1000`.
  - **Reactive:** `spring.r2dbc.pool.max-size=1`, `spring.r2dbc.pool.initial-size=1`,
    `spring.r2dbc.pool.max-acquire-time=1s`.
- Modify `guide/08-errors-and-responses.md`:
  - the servlet table gains a row for these exceptions;
  - the reactive "Handler types" list names them;
  - a new rule.
- Modify `guide/09-persistence.md`, `### Servlet` → "A pool with no free connection": an unwrapped
  one is now 500 `DATABASE_ERROR`, on both stacks (accepted: P38), not `INTERNAL_ERROR`.
- Modify `scripts/check-skill.sh`. §8 phrases gain `CannotCreateTransactionException`; add
  `DatabaseUnavailableIntegrationTest.java` to `KIT_REACTIVE_FILES` and `KIT_SERVLET_FILES`.
- Regenerate `RULES.md`.

- [ ] **Step 1: Write the failing tests:**
  - **Unit, servlet:**
    - `poolTimeoutIsDatabaseErrorWithoutItsTrace`: the existing `CannotGetJdbcConnectionException`
      wrapping `SQLTransientConnectionException` → 500, code `DATABASE_ERROR`, detail
      `Database operation failed`. The serialized body does not contain `CannotGetJdbcConnection`,
      `HikariPool`, `\tat ` or `at org.`.
    - `transactionStartFailureIsDatabaseError`:
      `new CannotCreateTransactionException("Could not open JDBC Connection for transaction", cause)`
      → 500 `DATABASE_ERROR`.
  - **Unit, reactive:**
    - `transactionStartFailureIsDatabaseError`: the same as servlet.
    - `poolAcquireTimeoutIsDatabaseError`:
      `new DataAccessResourceFailureException("Failed to obtain R2DBC Connection", new R2dbcTimeoutException("Connection acquisition timed out after 1000ms"))`
      → 500 `DATABASE_ERROR`; the body has no `R2dbcTimeout` and no `acquisition`.
  - **Integration, both stacks:**
    - `transactionStartWithNoFreeConnectionIsDatabaseError`: hold every pool connection
      (servlet: two `dataSource.getConnection()`; reactive: one `Mono.from(connectionFactory.create()).block()`
      in the test thread), then `GET …/db-probe` → 500 `$.error.code` = `DATABASE_ERROR` within
      2.5 s.
    - `readWithNoFreeConnectionIsDatabaseError`: the same for `GET …/db-read`.
- [ ] **Step 2: Run them and see them fail.** Run both `--kit-only` builds. Expected: FAIL, with
  `INTERNAL_ERROR` where `DATABASE_ERROR` was expected.
- [ ] **Step 3: Implement the handlers, the guide text and the rule.** The rule:
  `- **Enforced (kit)** A failure to get a database connection or to start a transaction answers 500 `DATABASE_ERROR`, logged once at ERROR with the exception, whichever layer met it first (`GlobalExceptionHandlerTest`, `DatabaseUnavailableIntegrationTest`). (accepted: P38)`
  Regenerate `RULES.md`.
- [ ] **Step 4: Run the checks.** Run both `--kit-only` builds, both full builds
  (`bash scripts/build-sample.sh`, `--stack servlet`) and `bash scripts/check-skill.sh all`.
  Expected: all `ok`. The template's `unreadableRowIsDatabaseError` still passes.
- [ ] **Step 5: Commit** `feat(kit): P38 — no connection or no transaction start answers DATABASE_ERROR on both stacks`.

### Task 3: P36, the pool rule on the reactive stack

**Files:**
- Move `kit/servlet/src/main/java/{{rootPath}}/core/config/HttpClientProperties.java` to
  `kit/common/src/main/java/{{rootPath}}/core/config/HttpClientProperties.java`, unchanged. It
  holds no stack type.
- Create `kit/common/src/main/java/{{rootPath}}/core/config/HttpClientPool.java`, holding what
  both stacks share:
  - the constants `POOL_NAME = "elioo-http-client"`, `MAX_IDLE_TIME` (30 s), `EVICTION_INTERVAL`
    (30 s) and `MAX_LIFE_TIME` (5 min);
  - the two builders, moved from the servlet `HttpClientConfig`:
    `static ConnectionProvider connectionProvider(HttpClientProperties, Duration maxIdleTime, Duration maxLifeTime)`
    and `static HttpClient httpClient(ConnectionProvider, HttpClientProperties)`.

  Reactor Netty is not in `STACK_TYPES`; confirm with `check-skill.sh kit`.
- Modify `kit/servlet/src/main/java/{{rootPath}}/core/config/HttpClientConfig.java` and
  `kit/servlet/src/test/java/{{rootPath}}/core/config/HttpClientConfigTest.java` to use
  `HttpClientPool`. Behaviour is unchanged.
- Create `kit/reactive/src/main/java/{{rootPath}}/core/config/HttpClientConfig.java`
  (`@Configuration(proxyBeanMethods = false)`, `@EnableConfigurationProperties(HttpClientProperties.class)`):
  - `@Bean(destroyMethod = "dispose") ConnectionProvider httpClientConnectionProvider(HttpClientProperties)`;
  - `@Bean ClientHttpConnector httpClientConnector(ConnectionProvider, HttpClientProperties)`,
    which returns `new ReactorClientHttpConnector(HttpClientPool.httpClient(…))`.

  Boot's `WebClient.Builder` must take this connector. Check `spring-boot-webclient` 4.1.3; if a
  connector bean is not picked up, add a `WebClientCustomizer` that sets `clientConnector(…)`. The
  test below pins it either way. `ReactiveFlagRefresher` keeps its own `elioo-flags` pool.
- Create `kit/reactive/src/main/java/{{rootPath}}/core/config/PoolSettingsCheck.java`, the
  servlet class's twin with
  `POOL_SETTINGS = List.of("spring.r2dbc.pool.max-size", "spring.r2dbc.pool.max-acquire-time", "elioo.http-client.max-connections", "elioo.http-client.pending-acquire-max-count", "elioo.http-client.connect-timeout", "elioo.http-client.response-timeout")`.
  `max-acquire-time` is in the list because r2dbc-pool waits forever without it.
- Modify `kit/reactive/src/main/resources/application.properties`. Add a pool block worded like
  the servlet one:
  - `spring.r2dbc.pool.max-size=${DB_POOL_MAX_SIZE:20}`;
  - `spring.r2dbc.pool.max-acquire-time=${DB_POOL_CONNECTION_TIMEOUT:3000}` (milliseconds,
    readable with the servlet stack's variable);
  - the four `elioo.http-client.*` lines exactly as on servlet.
- Tests:
  - create `kit/reactive/src/test/java/{{rootPath}}/core/config/PoolSettingsCheckTest.java` and
    `kit/reactive/src/test/java/{{rootPath}}/core/config/HttpClientConfigTest.java` (WireMock);
  - create `tests/sample/violations/reactive/db_pool_size_not_set/` (`TASKS` = `check`,
    `apply.sh` removing `^spring\.r2dbc\.pool\.max-size=`, `EXPECT` = `Pool setting missing` /
    `spring.r2dbc.pool.max-size`);
  - create `tests/sample/violations/reactive/http_client_pool_not_set/` (the same shape, removing
    `^elioo\.http-client\.max-connections=`).
- Modify `scripts/check-skill.sh`:
  - `KIT_COMMON_FILES` gains `HttpClientProperties.java` and `HttpClientPool.java`, and
    `KIT_SERVLET_FILES` loses `HttpClientProperties.java`;
  - `KIT_REACTIVE_FILES` gains the reactive `HttpClientConfig.java`, `PoolSettingsCheck.java`
    and both tests;
  - `check_kit` greps the reactive properties for `spring.r2dbc.pool.max-size` from
    `DB_POOL_MAX_SIZE`, `spring.r2dbc.pool.max-acquire-time` from an environment variable, and the
    four `elioo.http-client.*` lines; the servlet loop is extended to both stacks.
- Modify `guide/09-persistence.md`:
  - `### Reactive` gains `#### Outbound HTTP adapters`: Boot's `WebClient.Builder` on the kit's
    named pool, the property table (shared with servlet; refer to it), and `PoolSettingsCheck`'s
    six settings;
  - `### Rules`: a new `[reactive]` Enforced (kit) pool rule ending `(accepted: P36)`;
  - the two `[servlet]` Convention lines on pool sizes lose their tag. They name no stack type,
    and the sizing advice now applies to both stacks.
- Regenerate `RULES.md`.

**Interfaces:**
- Produces: `HttpClientPool.connectionProvider(…)` and `HttpClientPool.httpClient(…)` (common).
  On reactive, a context `WebClient.Builder` builds clients on `elioo-http-client`.

- [ ] **Step 1: Write the failing tests:**
  - **`PoolSettingsCheckTest` (reactive):** the servlet test's shape, with the six settings.
    - `missingSettingRefusesToStart`, parameterised over the six;
    - `allSetStarts`;
    - `blankSettingIsMissing`;
    - `checkRunsBeforeBinding`, with `HttpClientConfig`.
  - **`HttpClientConfigTest` (reactive):**
    - `fullPoolRefusesAtOnce`: max 1, pending 0, one call held by a WireMock delay; the second
      call fails within 500 ms with a `WebClientRequestException` caused by
      `PoolAcquirePendingLimitException`.
    - `hungDownstreamFailsAtTheResponseTimeout`: response-timeout 1 s, a 3 s delay; it fails at
      about 1 s with `ReadTimeoutException` in the cause chain.
    - `builderFromTheContextUsesTheNamedPool`: an `ApplicationContextRunner` with Boot's WebClient
      auto-configuration plus `HttpClientConfig` and a `SimpleMeterRegistry`. A call through the
      context's `WebClient.Builder` to WireMock answers 200, and a
      `reactor.netty.connection.provider.*` gauge tagged `name=elioo-http-client` exists.
    - `zeroTimeoutRefusesToStart`.
  - **Fixtures:** run `bash scripts/build-sample.sh --violation db_pool_size_not_set` and
    `--violation http_client_pool_not_set`.
- [ ] **Step 2: Run them and see them fail.** The fixtures print `FAIL sample: violation …: build
  passed (the rule did not fire)`; `--kit-only` fails to compile.
- [ ] **Step 3: Implement** the move, the reactive config and check, the properties, the guide
  and `check-skill.sh`. Regenerate `RULES.md`.
- [ ] **Step 4: Run the checks:**
  - both `--kit-only` builds;
  - both full builds;
  - `bash scripts/build-sample.sh --functional`;
  - both reactive fixtures, plus the servlet `db_pool_size_not_set` and `http_client_pool_not_set`
    with `--stack servlet`;
  - `bash scripts/check-skill.sh all`.

  Expected: every line `ok`, and each fixture reports `ok   sample --violation … (failed with: Pool setting missing …)`.
- [ ] **Step 5: Commit** `feat(kit): P36 — the pool rule on the reactive stack: R2DBC and WebClient pools set on purpose`.

### Task 4: P39, the page-size cap

**Files:**
- Create `kit/common/src/main/java/{{rootPath}}/core/validation/PageSizeRule.java`:

```java
public final class PageSizeRule {
    public static final int MAX_PAGE_SIZE = 100;
    public static final String SIZE_PARAMETER = "size";
    /** null, blank, or not all digits: no-op (Spring's resolver applies its default).
     *  All digits and > 100, at any length: AppException(FIELD_INVALID, "Invalid fields: size"). */
    public static void check(String rawSize);
}
```

- Servlet:
  - create `kit/servlet/src/main/java/{{rootPath}}/core/adapter/in/web/PageSizeInterceptor.java`,
    a `HandlerInterceptor` whose `preHandle` runs `PageSizeRule.check(request.getParameter("size"))`
    when the handler is a `HandlerMethod` with a `Pageable` parameter;
  - create `kit/servlet/src/main/java/{{rootPath}}/core/config/PageSizeConfig.java`, a
    `WebMvcConfigurer` that registers it;
  - in `kit/servlet/src/main/resources/application.properties`, add
    `spring.data.web.pageable.max-page-size=100` with its reason: one request's rows, memory and
    database time stay bounded; above it the request is refused (`PageSizeRule`), and this
    property is the second net.
- Reactive:
  - create `kit/reactive/src/main/java/{{rootPath}}/core/adapter/in/web/CappedPageableArgumentResolver.java`,
    a `SyncHandlerMethodArgumentResolver` for `Pageable`. It runs `PageSizeRule.check(exchange.getRequest().getQueryParams().getFirst("size"))`,
    then delegates to a `ReactivePageableHandlerMethodArgumentResolver` with
    `setMaxPageSize(PageSizeRule.MAX_PAGE_SIZE)`;
  - create `kit/reactive/src/main/java/{{rootPath}}/core/config/PageableConfig.java`, a
    `WebFluxConfigurer` that adds it through `configureArgumentResolvers`.
- Tests:
  - `kit/common/src/test/java/{{rootPath}}/core/validation/PageSizeRuleTest.java`;
  - `kit/<stack>/src/integrationTest/java/{{rootPath}}/integration/PageSizeIntegrationTest.java`,
    with a nested `@TestComponent` controller `GET /api/v1/test/kit-a/pages` that answers
    `pageable.getPageSize()`.
- Guide:
  - `guide/06-inbound.md`: in `### Servlet`, the controller paragraph adds the cap. `### Reactive`
    gains a line that a controller taking `Pageable` gets the kit's capped resolver, and that a
    functional handler reading `size` calls `PageSizeRule.check` itself. Two new rules.
  - `guide/09-persistence.md`: one line in "Port and adapter" saying a page is at most 100 rows.
- Modify `templates/README.md`: the servlet "The list" cell adds "a `size` above 100 is 400 `FIELD_INVALID`".
- Modify `scripts/check-skill.sh`:
  - §6 phrases gain `PageSizeRule` and `max-page-size`;
  - add the new files to the kit lists;
  - `check_kit` greps servlet for `^spring.data.web.pageable.max-page-size=100$`.
- Regenerate `RULES.md`.

- [ ] **Step 1: Write the failing tests:**
  - **`PageSizeRuleTest`:**
    - `atTheCapPasses`: `check("100")` throws nothing.
    - `aboveTheCapIsFieldInvalidNamingSize`: `check("101")` throws an `AppException` with code
      `FIELD_INVALID` and details `Invalid fields: size`.
    - `beyondIntRangeIsFieldInvalid`: `check("99999999999")` gives the same.
    - `absentOrNotANumberIsLeftToTheDefault`: `null`, `""`, `"abc"`, `"-5"` and `"0"` throw
      nothing.
  - **`PageSizeIntegrationTest`, both stacks:**
    - `size100Answers100`;
    - `size101Is400FieldInvalidNamingSize`: `$.error.code` = `FIELD_INVALID` and
      `$.error.detail` = `Invalid fields: size`;
    - `hugeSizeIs400Not500`: `size=99999999999`;
    - `noSizeUsesTheDefault20`;
    - `garbageSizeUsesTheDefault20`: `size=abc`;
    - servlet only: `maxPageSizePropertyMatchesTheRule`. The environment's
      `spring.data.web.pageable.max-page-size` equals `String.valueOf(PageSizeRule.MAX_PAGE_SIZE)`.
- [ ] **Step 2: Run them and see them fail.** Both `--kit-only` builds fail: compile errors, then
  200 where 400 was expected.
- [ ] **Step 3: Implement the code and the guide.** The two rules:
  - `**Enforced (kit)** A page `size` above 100 answers 400 `FIELD_INVALID` naming `size`, never a silent clamp; the resolver's own cap of 100 stays as a second net (`PageSizeIntegrationTest`). (accepted: P39)`
  - `**Convention** [reactive] A functional handler that reads `size` itself calls `PageSizeRule.check` before building its `Pageable`. (accepted: P39)`

  Regenerate `RULES.md`.
- [ ] **Step 4: Run the checks.** Run both `--kit-only` builds, both full builds, `--functional`
  and `check-skill.sh all`. Expected: all `ok`. The template's `listsOwnRecordsByPage` still
  passes.
- [ ] **Step 5: Commit** `feat(kit): P39 — a page size above 100 answers 400 FIELD_INVALID on both stacks`.

### Task 5: P40, a read across owners in the base layer

**Files:**
- Modify both `kit/<stack>/src/main/java/{{rootPath}}/core/base/OwnedRepositoryCustom.java` and
  `OwnedRepositoryCustomImpl.java`. The new methods delegate to the inherited `selectByCriteria` and
  `countByCriteria`, which already apply the live filter (with an OR kept inside it) and the sort
  mapping.
- Modify both `kit/<stack>/src/integrationTest/java/{{rootPath}}/integration/base/BaseRepositoryIntegrationTest.java`.
  The reactive one gains an `OTHER_OWNER` constant and an owner argument on its `insert` helper.
- Modify `guide/09-persistence.md`:
  - the base-layer table row for owned reads names the two methods;
  - both `#### The base layer` code blocks list them;
  - a short example: a pharmacist's pending-refill queue, `findPendingRefillsAcrossPatients(…)`
    on the port, called only from a use case behind the `pharmacist` route, with the test that the
    patient's route cannot reach it;
  - two rules.
- Modify `scripts/check-skill.sh`: §9 phrases gain `selectAcrossOwnersByCriteria`.
- Regenerate `RULES.md`.

**Interfaces:**
- Produces, on servlet:
  `List<T> selectAcrossOwnersByCriteria(Criteria criteria, Pageable pageable)` and
  `long countAcrossOwnersByCriteria(Criteria criteria)`.
- Produces, on reactive:
  `Flux<T> selectAcrossOwnersByCriteria(Criteria criteria, Pageable pageable)` and
  `Mono<Long> countAcrossOwnersByCriteria(Criteria criteria)`.

- [ ] **Step 1: Write the failing tests** (both stacks, a `@Nested` "reads across owners
  (accepted: P40)"):
  - `acrossOwnersReadsEveryOwnersLiveRows`: live `a` (OWNER), live `b` (OTHER_OWNER), deleted `c`
    (OTHER_OWNER), sorted by label → `[a, b]`.
  - `acrossOwnersCountMatchesTheRead` → 2.
  - `acrossOwnersRefusesAnUnmappedSort`: `Sort.by("deleted_at")` → `FIELD_INVALID` with details
    `deleted_at`.
  - `acrossOwnersKeepsAnOrInsideTheLiveFilter`: `where(label).is(a).or(label).is(c)` → `[a]`.
- [ ] **Step 2: Run them and see them fail.** Both `--kit-only` builds fail to compile.
- [ ] **Step 3: Implement the methods and the guide.** The rules:
  - `**Enforced (kit)** `selectAcrossOwnersByCriteria`/`countAcrossOwnersByCriteria` read every owner's rows through the live filter and resolve every sort property through the entity mapping (`BaseRepositoryIntegrationTest`). (accepted: P40)`
  - `**Convention** A read across owners is called only from a use case behind a non-owner role's route, through a port method whose name says so (`findPendingRefillsAcrossPatients`), with a test that the owner's route cannot reach it. (accepted: P40)`

  Regenerate `RULES.md`.
- [ ] **Step 4: Run the checks.** Run both `--kit-only` builds and `check-skill.sh all`. Expected:
  all `ok`.
- [ ] **Step 5: Commit** `feat(kit): P40 — a base-layer read across owners, live rows and mapped sorts only`.

### Task 6: The locking read, `findByIdForUpdate` and `findOwnedForUpdate`

**Files:**
- Modify both `kit/<stack>/src/main/java/{{rootPath}}/core/base/GenericRepositoryCustom.java` and
  `BaseRepositoryCustomImpl.java`, adding `findByIdForUpdate`.
- Modify both `OwnedRepositoryCustom.java` and `OwnedRepositoryCustomImpl.java`, adding
  `findOwnedForUpdate`.
- Approach:
  - First refuse outside a transaction:
    - **Servlet:** `TransactionSynchronizationManager.isActualTransactionActive()`.
    - **Reactive:** `org.springframework.transaction.reactive.TransactionSynchronizationManager.forCurrentTransaction()`,
      whose `NoTransactionException` is mapped.

    Either way the refusal is an `IllegalStateException` with the message
    `"<method> needs a transaction: the lock ends with it"`.
  - Then lock with one `SELECT <id> FROM <table> WHERE <id> = :id [AND <owner> = :owner] AND <deleted_at> IS NULL FOR UPDATE`.
    The table and columns come from the entity mapping, quoted as `update` already quotes them on
    servlet; values are bound. Servlet runs it through `JdbcClient`; reactive through the
    template's `DatabaseClient`, which joins the reactive transaction.
  - Then read the locked row through the existing live read in the same transaction.
- Modify both `BaseRepositoryIntegrationTest.java` files.
- Modify `guide/09-persistence.md`:
  - the base-layer table and both code blocks list the two methods;
  - one paragraph: read with the lock before an update whose "before" values matter (the audit
    trail, P46's design §5.1); the lock holds until the transaction ends;
  - one rule, untagged by decision because P46 stays proposed.
- Modify `scripts/check-skill.sh`: §9 phrases gain `findOwnedForUpdate` and `FOR UPDATE`.
- Regenerate `RULES.md`.

**Interfaces:**
- Produces, on servlet: `Optional<T> findByIdForUpdate(UUID id)` and
  `Optional<T> findOwnedForUpdate(UUID id, UUID ownerId)`.
- Produces, on reactive: `Mono<T> findByIdForUpdate(UUID id)` and
  `Mono<T> findOwnedForUpdate(UUID id, UUID ownerId)`.

- [ ] **Step 1: Write the failing tests** (both stacks, `@Nested` "locking reads"). Servlet uses
  `TransactionTemplate` and an executor for the second transaction; reactive uses
  `TransactionalOperator` and `Mono.delay`.
  - `findByIdForUpdateReadsTheLiveRow`, through `probes`, inside a transaction.
  - `softDeletedRowIsEmpty`.
  - `findOwnedForUpdateNeedsTheOwner`: OTHER_OWNER → empty.
  - `secondWriterWaitsAndSeesTheFirstWritersValue`:
    - transaction A runs `findOwnedForUpdate`, then `updateOwned(label = "after-a")`, then holds
      500 ms and commits;
    - transaction B starts 100 ms later and runs `findOwnedForUpdate`;
    - B's row has label `after-a`, and B's read returned no earlier than 350 ms after B started.
  - `outsideATransactionIsRefused`: both methods → `IllegalStateException` whose message contains
    `needs a transaction` (Review Focus 5).
- [ ] **Step 2: Run them and see them fail.** Both `--kit-only` builds fail to compile.
- [ ] **Step 3: Implement the methods and the guide.** The rule:
  `**Enforced (kit)** `findByIdForUpdate`/`findOwnedForUpdate` lock the live row (`SELECT … FOR UPDATE`) until the transaction ends, read it after the lock, and refuse to run outside a transaction (`BaseRepositoryIntegrationTest`).`
  Regenerate `RULES.md`.
- [ ] **Step 4: Run the checks.** Run both `--kit-only` builds and `check-skill.sh all`, then grep
  for `.findById(`; check-skill's hygiene part must stay `ok`.
- [ ] **Step 5: Commit** `feat(kit): base-layer locking reads, findByIdForUpdate and findOwnedForUpdate`.

### Task 7: Auth §5.2, roles from a claim path, case-insensitive roles, `aud` names the system

**Files:**
- Create `kit/common/src/main/java/{{rootPath}}/core/security/RolesClaim.java`:

```java
public final class RolesClaim {
    /** Dotted path ("realm_access.roles") or a top-level name ("roles"). Missing path, a non-list
     *  value, or a middle segment that is not a Map: empty set. Non-String items and blanks skipped. */
    public static Set<String> read(Map<String, ?> claims, String path);
    /** strip(), then toUpperCase(Locale.ROOT). */
    public static String normalise(String role);
}
```

- Modify `kit/common/src/main/java/{{rootPath}}/core/security/SecurityProperties.java`.
  `rolesClaim` must match `[^.\s]+(\.[^.\s]+)*`; otherwise throw
  `IllegalArgumentException("elioo.security.roles-claim: '<value>' is not a claim path (names separated by dots)")`.
- Modify both `kit/<stack>/src/main/java/{{rootPath}}/core/security/SecurityConfig.java`. Replace
  `JwtGrantedAuthoritiesConverter` with a converter that runs
  `RolesClaim.read(jwt.getClaims(), properties.rolesClaim())` and makes each role a
  `SimpleGrantedAuthority("ROLE_" + role)`.
- Modify both `TrustGatewayAuthenticationConverter.java` files: every header role goes through
  `RolesClaim.normalise`.
- Modify both `application.properties`: `elioo.security.roles-claim=${JWT_ROLES_CLAIM:roles}`, with
  a comment that a provider which nests roles uses a dotted path such as `realm_access.roles`.
- Modify `kit/common/src/integrationTest/java/{{rootPath}}/integration/security/TestJwts.java`. Add
  `public static String withClaim(String subject, String claim, Object value)`; `sign(…)` takes
  extra claims.
- Tests:
  - `kit/common/src/test/java/{{rootPath}}/core/security/RolesClaimTest.java`;
  - modify `kit/common/src/test/java/{{rootPath}}/core/security/SecurityPropertiesTest.java`;
  - create `kit/<stack>/src/integrationTest/java/{{rootPath}}/integration/security/RolesClaimPathIntegrationTest.java`
    (`@Import(WhoAmIRoute.class)`, `@TestPropertySource(properties = "elioo.security.roles-claim=realm_access.roles")`);
  - modify both `TrustGatewayModeIntegrationTest.java` files.
- Modify `guide/06-inbound.md`, `### Security`. Write it with no provider product names.
  - Q3 says the roles come from `elioo.security.roles-claim`, a name or a dotted path
    (`realm_access.roles`), and are matched regardless of case.
  - The issuer/audience bullet says `aud` names **the system** (for example `health-api`), not the
    service. One user token is forwarded from service to service, so every service of the system
    accepts it, while the check still refuses tokens the same issuer made for another system.
    `JWT_AUDIENCE` and the start-up refusal without it are unchanged.
  - A "Per system and environment" table of settings set on every service:
    - `spring.security.oauth2.resourceserver.jwt.issuer-uri` (the provider's public issuer);
    - `spring.security.oauth2.resourceserver.jwt.jwk-set-uri`: the provider's internal key-set URL,
      so keys are fetched inside the cluster while `iss` is checked against the public issuer; not
      set when the provider has one public URL;
    - `JWT_AUDIENCE` (the system's audience);
    - `elioo.security.roles-claim` (`roles` by default, or the provider's path).
  - Roles the service does not know (`offline_access`, `default-roles-<realm>`) are harmless:
    they match no route.
  - Two rules.
- Modify `skills/elioo-java-style/decisions.md`. Under `## Amendments`, add:
  `- D4, 2026-12-03 (auth design §5.2): a token's `aud` names the system, not the service — one user token is forwarded between the system's services, and the audience check still refuses another system's tokens; roles are read from `elioo.security.roles-claim`, a claim name or a dotted path, and match regardless of case (token and trust-gateway header).`
  Edit the D4 table row's Verdict to end with "; `aud` names the system (amended 2026-12-03)".
- Modify `scripts/check-skill.sh`:
  - §6 phrases gain `realm_access.roles`, `names the system`, `jwk-set-uri` and `roles-claim`;
  - the new files go into the kit lists.
- Regenerate `RULES.md`.

- [ ] **Step 1: Write the failing tests:**
  - **`RolesClaimTest`:**
    - `topLevelName`: `{"roles": ["DOCTOR"]}` → `{DOCTOR}`.
    - `dottedPath`: `{"realm_access": {"roles": ["doctor", "offline_access"]}}` →
      `{DOCTOR, OFFLINE_ACCESS}`.
    - `missingIsEmpty`.
    - `nonListIsEmpty`: `"roles": "DOCTOR"` → empty.
    - `middleNotAnObjectIsEmpty`: `{"realm_access": "doctor"}` → empty.
    - `nonStringItemsSkipped`: `["doctor", 7, null, ["x"]]` → `{DOCTOR}`.
    - `whitespaceAndCaseNormalised`: `[" Doctor ", "", "  "]` → `{DOCTOR}`.
    - `upperCaseIgnoresTheDefaultLocale`: with `Locale.setDefault(Locale.forLanguageTag("tr"))`,
      restored in `finally`, `["title"]` → `{TITLE}` (Review Focus 4).
  - **`SecurityPropertiesTest`:**
    - `rolesClaimAcceptsADottedPath`;
    - `rolesClaimWithAnEmptySegmentIsRefused`: `realm_access..roles`, `.roles` and `roles.`.
  - **`RolesClaimPathIntegrationTest`, both stacks:**
    - `nestedLowerCaseRolesReachTheRoleRoute`:
      `withClaim("user-a", "realm_access", Map.of("roles", List.of("kit-a", "offline_access")))`
      on `WhoAmIRoute.PATH` → 200, and `$.roles` contains `KIT-A`.
    - `missingPathIs403OnARoleRouteAnd200OnAPublicOne`: `TestJwts.token("user-a", "KIT-A")` (a
      top-level claim, not the configured path) → 403 on `PATH`; no token on `PUBLIC_PATH` → 200.
    - `middleSegmentNotAnObjectGivesNoRoles`: `withClaim("user-a", "realm_access", "kit-a")` →
      403, not 500.
  - **`TrustGatewayModeIntegrationTest`, both stacks:** `lowerCaseRolesHeaderMatches`:
    `x-roles: kit-a` → 200 on `PATH`, `$.roles[0]` = `KIT-A`.
- [ ] **Step 2: Run them and see them fail.** Both `--kit-only` builds fail: compile errors, then
  403 where 200 was expected.
- [ ] **Step 3: Implement the code, the guide and the amendment.** The rules:
  - `**Enforced (kit)** Roles come from `elioo.security.roles-claim`, a claim name or a dotted path (`realm_access.roles`); a missing path or a non-list value means no roles, never an error; role names match regardless of case, from a token or the trust-gateway roles header (`RolesClaimPathIntegrationTest`, `TrustGatewayModeIntegrationTest`). (decided: D4)`
  - `**Convention** A token's audience names the system, not the service (`JWT_AUDIENCE`); every service of the system checks it. (decided: D4)`

  Regenerate `RULES.md`.
- [ ] **Step 4: Run the checks.** Run both `--kit-only` builds, both full builds and
  `check-skill.sh all`. Expected: all `ok`, and every existing security test unchanged and green.
- [ ] **Step 5: Commit** `feat(kit): roles from a claim path, matched regardless of case; aud names the system (D4 amended)`.

### Task 8: Idempotency, the common core

**Files:**
- Create in `kit/common/src/main/java/{{rootPath}}/core/idempotency/`: `IdempotencyKey.java`,
  `RequestFingerprint.java`, `Claim.java` and `IdempotencyProperties.java`.
- Modify `kit/common/src/main/java/{{rootPath}}/core/validation/ErrorCode.java`. After `CONFLICT`,
  add:
  - `// The same Idempotency-Key still running, or sent with another request (P44)`;
  - `IDEMPOTENCY_IN_PROGRESS(409, "A request with this Idempotency-Key is still running; retry later")`;
  - `IDEMPOTENCY_KEY_REUSED(422, "This Idempotency-Key was used for a different request")`.

  The anchor line `// Domain codes go here, one block per slice` stays.
- Create `kit/common/src/main/resources/db/changelog/create-idempotency-key-table.sql`. It is
  formatted SQL:
  - `--changeset elioo:{{date}}-create-idempotency-key-table`, plus a comment;
  - `CREATE TABLE {{schema}}.idempotency_key` with `scope text NOT NULL`, `idem_key text NOT NULL`,
    `fingerprint text NOT NULL`, `result_type text`, `result_id uuid`, `status_code int`,
    `created_at timestamptz NOT NULL DEFAULT now()`, and `PRIMARY KEY (scope, idem_key)`;
  - `CREATE INDEX idempotency_key_created_at_idx ON {{schema}}.idempotency_key (created_at)`;
  - `COMMENT ON TABLE` and `COMMENT ON COLUMN` for each column, naming it a stated exception to
    the table rules;
  - `--rollback DROP TABLE {{schema}}.idempotency_key;`.
- Modify `kit/common/src/main/resources/db/changelog/db.changelog-master.yaml` to include it after
  `create-schema.sql`.
- Modify `kit/common/src/integrationTest/java/{{rootPath}}/integration/LiquibaseMigrationTest.java`:
  `appliesToAnEmptyDatabase` asserts that `tablesInSchema(connection)` contains `idempotency_key`.
  The FILL comment keeps saying that slice tables are asserted here.
- Tests: `kit/common/src/test/java/{{rootPath}}/core/idempotency/IdempotencyKeyTest.java` and
  `RequestFingerprintTest.java`.
- Modify `scripts/check-skill.sh`: the new files go into `KIT_COMMON_FILES`.

**Interfaces (Produces):**

```java
public final class IdempotencyKey {
    public static final String HEADER = "Idempotency-Key";
    /** missing (null) → AppException(FIELD_REQUIRED, "Missing header: Idempotency-Key");
     *  not ^[A-Za-z0-9_-]{1,255}$ (empty included) → AppException(FIELD_INVALID, "Invalid header: Idempotency-Key"). */
    public static String checkHeader(String raw);
    public static IdempotencyKey of(String scope, String key, String method, String routePattern,
                                    Map<String, String> pathVariables, RequestFingerprint fingerprints);
    public IdempotencyKey withCommand(Object command);   // a copy with the fingerprint set
    public String scope();
    public String key();
    public String fingerprint();                          // IllegalStateException before withCommand
}
public final class RequestFingerprint {
    public RequestFingerprint(JsonMapper jsonMapper);     // rebuilt: properties sorted alphabetically, map entries by key
    /** lower-case hex SHA-256 of method + "\n" + routePattern + "\n" + canonical(pathVariables) + "\n" + canonical(command) */
    public String of(String method, String routePattern, Map<String, String> pathVariables, Object command);
}
public sealed interface Claim permits Claim.Claimed, Claim.Replay {
    record Claimed() implements Claim { }
    record Replay(String resultType, UUID resultId, int statusCode) implements Claim { }
}
@ConfigurationProperties("elioo.idempotency") @Validated
public record IdempotencyProperties(@NotNull Duration ttl, @NotNull Duration cleanupInterval) { }
```

- [ ] **Step 1: Write the failing tests:**
  - **`IdempotencyKeyTest`:**
    - `missingHeaderIsFieldRequired`;
    - `emptyHeaderIsFieldInvalid`: `""` (Review Focus 2);
    - `headerWithASpaceIsFieldInvalid`;
    - `header256CharsIsFieldInvalid`;
    - `header255CharsIsAccepted`;
    - `uuidAndUnderscoreAreAccepted`;
    - `fingerprintBeforeCommandIsRefused`;
    - `withCommandSetsTheFingerprintAndKeepsScopeAndKey`.

    Each refusal asserts the exact code and details string from the Interfaces block.
  - **`RequestFingerprintTest`:**
    - `sameInputsSameHash`;
    - `keyOrderAndFormattingDoNotMatter`: a record and a `LinkedHashMap` with the same fields in
      another order give the same hash;
    - `pathVariableChangesTheHash`, `routePatternChangesTheHash` and `methodChangesTheHash`;
    - `knownVector`: `of("POST", "/api/v1/x/{id}", Map.of("id", "7"), Map.of("b", 1, "a", "x"))`
      equals the hex of
      `printf '%s' $'POST\n/api/v1/x/{id}\n{"id":"7"}\n{"a":"x","b":1}' | shasum -a 256`.
      Compute it once and pin the literal in the test.
- [ ] **Step 2: Run them and see them fail.** `bash scripts/build-sample.sh --kit-only` fails to
  compile.
- [ ] **Step 3: Implement the classes, the codes and the changeset.**
- [ ] **Step 4: Run the checks.** Run both `--kit-only` builds and `check-skill.sh all`. The
  templates part checks every kit changeset's header. Expected: all `ok`, and
  `LiquibaseMigrationTest` passes all three tests, rollback included.
- [ ] **Step 5: Commit** `feat(kit): P44 core — IdempotencyKey, request fingerprint, codes and the idempotency_key table`.

### Task 9: Idempotency on the servlet stack

**Files** (all under `kit/servlet/src/main/java/{{rootPath}}/core/idempotency/` unless named):
- `IdempotencyPort.java`.
- `IdempotencyStore.java`, an `@Component` implementing the port with `JdbcClient`.
  - **`claim`:**
    1. Refuse outside a transaction:
       `IllegalStateException("IdempotencyPort.claim needs the use case's transaction")`.
    2. Run `SET LOCAL lock_timeout = '5s'`.
    3. Run `INSERT … (scope, idem_key, fingerprint) VALUES (…) ON CONFLICT (scope, idem_key) DO NOTHING RETURNING scope`.
    4. Run `SET LOCAL lock_timeout TO DEFAULT`.
    5. If no row came back, select the stored row. Another fingerprint →
       `AppException(IDEMPOTENCY_KEY_REUSED)`; the same → `Replay`.
    6. A `DataAccessException` with SQL state `55P03` in its cause chain, read through
       `SQLException.getSQLState()` → `AppException(IDEMPOTENCY_IN_PROGRESS)`.
    7. On `Claimed`, register a `TransactionSynchronization`. Its `beforeCommit` throws
       `IllegalStateException("Idempotency-Key claimed but not completed: the use case must call complete(…) before its transaction commits")`
       unless `complete` ran for that key in this transaction. Track the keys in a transaction
       resource.
  - **`complete`:** `UPDATE … SET result_type, result_id, status_code`.
  - **`purgeExpired`:** repeats
    `DELETE FROM {{schema}}.idempotency_key WHERE (scope, idem_key) IN (SELECT scope, idem_key FROM {{schema}}.idempotency_key WHERE created_at < now() - make_interval(secs => :ttl) ORDER BY created_at LIMIT 1000 FOR UPDATE SKIP LOCKED)`
    until a batch deletes fewer than 1 000, and returns the total.
- `IdempotencyKeyArgumentResolver.java`, a `HandlerMethodArgumentResolver` for `IdempotencyKey`.
  It reads:
  - the key: `IdempotencyKey.checkHeader(request.getHeader(HEADER))`;
  - the scope: the authenticated subject from `SecurityContextHolder`, where anonymous or none →
    `AppException(AUTH_REQUIRED)`;
  - the method;
  - the route pattern, from `HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE`;
  - the path variables, from `HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE`.
- `IdempotencyWebConfig.java`, a `WebMvcConfigurer` that registers the resolver and provides the
  `RequestFingerprint` bean from the context's `JsonMapper`. Controller tests import this class.
- `IdempotencyConfig.java`: `@EnableConfigurationProperties(IdempotencyProperties.class)`, and
  starts `IdempotencyKeyExpiry`.
- `IdempotencyKeyExpiry.java`: a single virtual-thread scheduled executor named
  `elioo-idempotency-expiry`, running `purgeExpired()` every `cleanup-interval`, with the first run
  after one interval. It logs the count at DEBUG. A failure logs WARN with the exception, and the
  next run tries again.
- `IdempotencyRouteCheck.java`, on `RouteRoleCheck`'s model. A handler method with an
  `IdempotencyKey` parameter whose pattern's role segment is `public` refuses the start:
  `IllegalStateException("A public route takes IdempotencyKey: <METHOD> <pattern> (GUIDE §6: a public route cannot be idempotent)")`.
- `kit/servlet/src/main/resources/application.properties`, with comments:
  - `elioo.idempotency.ttl=${IDEMPOTENCY_TTL:24h}`;
  - `elioo.idempotency.cleanup-interval=${IDEMPOTENCY_CLEANUP_INTERVAL:10m}`.
- `kit/servlet/src/test/java/{{rootPath}}/ArchitectureTest.java`: a new rule
  `idempotency_store_is_the_kits`. No class outside `{{root}}.core.idempotency..` depends on
  `IdempotencyStore`. Its Javadoc names `idempotency_key` as the stated exception to the table
  rules (no UUIDv7 id, no audit columns, no `deleted_at`), the place `outbox_event` joins with
  messaging.
- Create `tests/sample/violations/common/idempotency_store_is_the_kits/`:
  - `files/services/meds/src/main/java/com/elioo/sample/vitalsign/adapter/out/persistence/KeyPeek.java`,
    with `static Object peek(IdempotencyStore store) { return store; }`;
  - `EXPECT` = `idempotency_store_is_the_kits` / `KeyPeek`.
- Tests:
  - `kit/servlet/src/test/java/{{rootPath}}/core/idempotency/IdempotencyKeyArgumentResolverTest.java`;
  - `IdempotencyRouteCheckTest.java`;
  - `kit/servlet/src/integrationTest/java/{{rootPath}}/integration/idempotency/IdempotencyIntegrationTest.java`;
  - its test-only `@TestComponent`s, `IdempotencyProbeRoute.java` and `IdempotencyProbeService.java`.
    - **`IdempotencyProbeRoute`:** `POST /api/v1/test/kit-a/groups/{groupId}/probes`, taking
      `Caller`, `IdempotencyKey` and `@RequestBody ProbeCommand(String label)`. It calls
      `service.create(caller, groupId, command, key.withCommand(command))` and answers 201 with
      `{id}`.
    - **`IdempotencyProbeService`:** `@Transactional`. Claim first. Then insert into a probe table
      the test creates and drops, `{{schema}}.idem_probe(id uuid primary key, group_id uuid, label text)`.
      Then `complete(key, "probe", id, 201)`. A `Replay` reads the row by id (404 `NOT_FOUND` when
      gone). The test steers it with `AtomicReference<Duration> holdNext`, `AtomicBoolean failNext`
      (throws `AppException(CONFLICT)` after the insert) and `AtomicBoolean skipCompleteNext`.
- Modify `scripts/check-skill.sh`. The new main files and tests go into `KIT_SERVLET_FILES`, and
  `check_kit` greps the servlet properties for both `elioo.idempotency.*` lines.

**Interfaces:**
- Consumes: Task 8's types and `ErrorCode`s.
- Produces:

```java
public interface IdempotencyPort {
    Claim claim(IdempotencyKey key);
    void complete(IdempotencyKey key, String resultType, UUID resultId, int statusCode);
}
// IdempotencyStore implements IdempotencyPort; public int purgeExpired();
```

- [ ] **Step 1: Write the failing tests:**
  - **`IdempotencyKeyArgumentResolverTest`:**
    - `missingKeyIsFieldRequired`;
    - `malformedKeyIsFieldInvalid`;
    - `noCallerIsAuthRequired`;
    - `readsScopeMethodPatternAndPathVariables`: a `MockHttpServletRequest` with the two
      `HandlerMapping` attributes set; the fingerprint equals `RequestFingerprint.of(…)` for the
      same inputs after `withCommand`.
  - **`IdempotencyRouteCheckTest`:**
    - `publicRouteTakingTheKeyRefusesToStart`: an `ApplicationContextRunner` with a test controller
      under `/api/v1/test/public/x`; the failure message equals the one above.
    - `roleRouteTakingTheKeyStarts`.
  - **`IdempotencyIntegrationTest`.** Every request carries `TestJwts.token("user-a", "KIT-A")`
    unless named otherwise, and each assertion reads the envelope.
    - `retryReplaysSameIdAndStatus`: two POSTs with the same key and body → both 201, same
      `$.data.id`.
    - `retryWritesNothing`: after two POSTs, `idem_probe` has 1 row and `idempotency_key` has 1
      row.
    - `differentBodyIs422`: the same key with label `b` → 422 `IDEMPOTENCY_KEY_REUSED`.
    - `sameBodyOtherPathVariableIs422`: the same key and body, another `groupId` → 422.
    - `bodyFormattingDoesNotMatter`: the same fields, reordered with extra whitespace → 201, same
      id.
    - `concurrentRetryWaitsThenReplays`: `holdNext=1s`; the second POST is sent 200 ms after the
      first; both 201, same id, one row.
    - `retryAfterFirstRollsBackRunsAgain`: `holdNext=1s` and `failNext`; the first → 409
      `CONFLICT`; the concurrent second → 201, one row.
    - `waitOver5sIs409InProgress`: `holdNext=7s`; the second → 409 `IDEMPOTENCY_IN_PROGRESS`, in
      under 6.5 s.
    - `rollbackFreesTheKey`: `failNext` → 409; then the same key and body → 201; one key row.
    - `claimWithoutCompleteFailsTheTransaction`: `skipCompleteNext` → 500 `INTERNAL_ERROR`; 0 probe
      rows and 0 key rows.
    - `keysAreScopedPerUser`: the same key and body from `user-a` and `user-b` → two ids, two rows.
    - `missingKeyIs400`: 400 `FIELD_REQUIRED`, `$.error.detail` = `Missing header: Idempotency-Key`.
    - `malformedKeyIs400`: `""`, `"has space"` and 256 × `a` → 400 `FIELD_INVALID`.
    - `claimOutsideATransactionIsRefused`: `store.claim(…)` called directly →
      `IllegalStateException`.
    - `expiryDeletesOnlyOldKeysInBatches`: insert 2 500 completed rows with
      `created_at = now() - interval '25 hours'` and 3 fresh rows; `purgeExpired()` returns 2 500,
      and 3 rows remain.
    - `expirySkipsLockedRows`: one old row is locked `FOR UPDATE` in another open transaction;
      `purgeExpired()` returns in under 1 s and that row remains.
  - **Fixture:** `bash scripts/build-sample.sh --stack servlet --violation idempotency_store_is_the_kits`.
- [ ] **Step 2: Run them and see them fail.**
  `bash scripts/build-sample.sh --stack servlet --kit-only` fails to compile, and the fixture prints
  `the rule did not fire`.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run the checks.** Run `bash scripts/build-sample.sh --stack servlet --kit-only`,
  `--stack servlet` (full), the servlet fixture and `check-skill.sh all`. Expected: all `ok`.
  The full build stays green because no template uses the key yet.
- [ ] **Step 5: Commit** `feat(kit): P44 on the servlet stack — resolver, claim in the transaction, before-commit check, expiry`.

### Task 10: Idempotency on the reactive stack

**Files:** the same set as Task 9, under `kit/reactive/…/core/idempotency/` and its test folders,
with these differences:
- **`IdempotencyStore`:** R2DBC through `DatabaseClient`, the same statements, all inside the use
  case's reactive transaction. The transaction check and the before-commit registration go through
  `org.springframework.transaction.reactive.TransactionSynchronizationManager.forCurrentTransaction()`.
  The `55P03` case is read from `R2dbcException.getSqlState()` in the cause chain. Nothing blocks.
- **`IdempotencyKeyArgumentResolver`:** a reactive `HandlerMethodArgumentResolver`. It reads the
  scope from `ReactiveSecurityContextHolder`, and the pattern and variables from the exchange's
  `HandlerMapping` attributes. It also has
  `public static Mono<IdempotencyKey> from(ServerRequest request)` for functional handlers, with
  the pattern from `RouterFunctions.MATCHING_PATTERN_ATTRIBUTE` and the variables from
  `request.pathVariables()`.
- **`IdempotencyWebConfig`:** a `WebFluxConfigurer`.
- **`IdempotencyKeyExpiry`:** `Flux.interval(cleanupInterval)` on its own `Schedulers.newSingle("elioo-idempotency-expiry")`,
  disposed on shutdown.
- **`IdempotencyRouteCheck`:** reads the reactive `RequestMappingHandlerMapping`. A functional route
  cannot declare the parameter; on a public route `from(request)` answers 401, since a public route
  has no caller.
- `kit/reactive/src/test/java/{{rootPath}}/ArchitectureTest.java` gets the same rule
  `idempotency_store_is_the_kits`.
- `kit/reactive/src/main/resources/application.properties` gets the same two lines.

**Interfaces:**
- Consumes: Task 8's types.
- Produces:

```java
public interface IdempotencyPort {
    Mono<Claim> claim(IdempotencyKey key);
    Mono<Void> complete(IdempotencyKey key, String resultType, UUID resultId, int statusCode);
}
// IdempotencyStore implements IdempotencyPort; public Mono<Integer> purgeExpired();
// IdempotencyKeyArgumentResolver.from(ServerRequest): Mono<IdempotencyKey>
```

- [ ] **Step 1: Write the failing tests.** These are Task 9's tests, under the same names, using
  `WebTestClient`, `DatabaseClient` and `StepVerifier`. Add:
  - `fromServerRequestReadsTheMatchingPattern`, in the resolver test;
  - `cancelledFirstRequestReleasesTheKey`, in the integration test (Review Focus 1):
    1. Set `holdNext=2s`.
    2. Send the first POST through a `WebClient` and dispose its subscription after 300 ms.
    3. Wait until `idem_probe` and `idempotency_key` hold 0 rows; poll for up to 3 s.
    4. A second POST with the same key and body → 201, and then exactly one row in each table.
- [ ] **Step 2: Run them and see them fail.** `bash scripts/build-sample.sh --kit-only` fails to
  compile, and `--violation idempotency_store_is_the_kits` prints `the rule did not fire`.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run the checks.** Run `bash scripts/build-sample.sh --kit-only`, the full build,
  `--functional`, the reactive fixture and `check-skill.sh all`. Expected: all `ok`.
- [ ] **Step 5: Commit** `feat(kit): P44 on the reactive stack — claim in the reactive transaction, cancellation frees the key`.

### Task 11: Idempotency in the templates, the guide and the decision

**Files:**
- Modify `templates/<stack>/main/application/port/in/{{Feature}}UseCase.java`: `create` takes a
  third parameter, `IdempotencyKey key`.
- Modify `templates/<stack>/main/application/service/{{Feature}}Service.java`:
  - inject `IdempotencyPort`;
  - add `private static final String RESULT_TYPE = "{{feature}}";`;
  - in `create` (`@Transactional`), `claim(key)` is the first call, before the owner lookup;
  - a `Replay` reads `findLiveByIdAnd{{Owner}}Id(replay.resultId(), owner)` and maps it, or answers
    `{{FEATURE}}_NOT_FOUND`. It writes nothing and logs INFO `{{Feature}} create replayed: id={}`;
  - `Claimed` creates as today, then `complete(key, RESULT_TYPE, saved.id(), 201)` is the last
    call;
  - the reactive version is one chain.
- Modify `templates/<stack>/main/adapter/in/controller/{{Feature}}Controller.java`:
  - `create` takes `@Parameter(hidden = true) IdempotencyKey key` and passes
    `key.withCommand(request)`;
  - `@Operation(parameters = @Parameter(in = ParameterIn.HEADER, name = "Idempotency-Key", required = true, description = "A UUID per user action; resend the same one on a retry"))`;
  - the class Javadoc names the header.
- Modify `templates/reactive/functional/adapter/in/handler/{{Feature}}Handler.java`: `create` zips
  `IdempotencyKeyArgumentResolver.from(request)` with the caller and body.
- Modify `templates/<stack>/test/application/service/{{Feature}}ServiceTest.java`. Add
  `@Mock IdempotencyPort`; existing `create` tests stub `claim` → `new Claim.Claimed()`.
- Modify `templates/<stack>/test/adapter/in/controller/{{Feature}}ControllerTest.java`:
  - `@Import` gains `IdempotencyWebConfig.class`;
  - existing create requests send `Idempotency-Key`;
  - `verify(useCase, never()).create(any(), any())` becomes three-argument.
- Modify `templates/<stack>/integrationTest/{{Feature}}ApiIntegrationTest.java`. Every existing
  create sends a fresh `Idempotency-Key` (`UUID.randomUUID()`).
- Modify `tests/sample/up.sh`. The create sends `-H "Idempotency-Key: $key"`, where `key` comes
  from `uuidgen`. A new step, "retry with the same key", sends the same POST again and checks 201
  with the same id.
- Modify `guide/06-inbound.md`:
  - a subsection `### Idempotent endpoints`, shared: marking by taking `IdempotencyKey`; the
    header contract for clients (a UUID per user action, the same one on retry, within minutes);
    which endpoints may be marked (one resource by id); that public routes cannot be;
  - the controller samples show the parameter;
  - rules.
- Modify `guide/08-errors-and-responses.md`: the catalogue sample adds both codes, and a rule.
- Modify `guide/09-persistence.md`:
  - `### Idempotency: the claim inside the transaction`, shared: claim first, complete last, the
    replay through the owner-scoped read, the before-commit check, the 5 s wait, expiry, and the
    `idempotency_key` exception;
  - a short code sample under `### Reactive` and `### Servlet` each;
  - rules.
- Modify `skills/elioo-java-style/decisions.md` for P44:
  - `Status: accepted`, `Decided: 2026-12-04`;
  - append the line `Spec: `docs/superpowers/specs/2026-12-04-idempotency-design.md``;
  - `Change:` drops "to be designed after the gateway" and says "as the spec".
- Modify `templates/README.md`:
  - "What the templates expect to exist" names `IdempotencyKey`, `IdempotencyPort` and the
    `idempotency_key` changeset;
  - the per-stack table's use-case row notes that `create(caller, request, key)` is idempotent.
- Modify `scripts/check-skill.sh`:
  - §6 phrases gain `IdempotencyKey` and `Idempotency-Key`;
  - §8 phrases gain `IDEMPOTENCY_KEY_REUSED` and `IDEMPOTENCY_IN_PROGRESS`;
  - §9 phrases gain `IdempotencyPort.claim` and `idempotency_key`;
  - `check_templates` checks that both stacks' controller templates contain `IdempotencyKey key`.
- Regenerate `RULES.md`.

**Interfaces:**
- Consumes: Tasks 9 and 10 (`IdempotencyPort`, `Claim`, `IdempotencyWebConfig`,
  `IdempotencyKeyArgumentResolver.from`).
- Produces: `{{Feature}}UseCase.create(Caller caller, Create{{Feature}}RequestDto request, IdempotencyKey key)`
  (`Mono<{{Feature}}ResponseDto>` on reactive).

- [ ] **Step 1: Write the failing tests** (both stacks):
  - **`{{Feature}}ServiceTest`:**
    - `claimsBeforeAnyWriteAndCompletesLast`: `InOrder` over claim, the owner lookup, the
      persistence create, and `complete(key, "{{feature}}", id, 201)`.
    - `replayReadsTheStoredIdAndWritesNothing`: `claim` → `Replay("{{feature}}", id, 201)`; the
      persistence create and `complete` are never called.
    - `replayOfDeletedResourceIs404`: the replay read is empty → `{{FEATURE}}_NOT_FOUND`.
    - `refusedCreateIsNeverCompleted`: an invalid value → `complete` is never called.
  - **`{{Feature}}ControllerTest`:** `missingKeyIs400`: no header → 400 `FIELD_REQUIRED`, and
    `create` is never called.
  - **`{{Feature}}ApiIntegrationTest`:**
    - `missingKeyIs400`;
    - `retryReplaysSameIdAndStatus`;
    - `retryWritesNothing`: one `{{table}}` row and one `idempotency_key` row;
    - `differentBodyIs422`;
    - `keysAreScopedPerUser`;
    - `replayOfDeletedResourceIs404`: soft-delete the row with SQL, then retry → 404
      `{{FEATURE}}_NOT_FOUND`;
    - `retryAfterRefusalRunsAgain`: an unknown identity → 404 `{{OWNER}}_NOT_FOUND`; insert the
      owner row; the same key and body → 201.
- [ ] **Step 2: Run them and see them fail.** `bash scripts/build-sample.sh` and
  `--stack servlet` fail to compile against the old use case.
- [ ] **Step 3: Implement the templates, the smoke step, the guide and the decision.** The rules:
  - §6: `**Convention** A create endpoint takes `IdempotencyKey` unless its slice states why not; only an endpoint whose result is one resource identified by an id may (a list, a batch or no body is unmarked with its reason). (accepted: P44)`
  - §6: `**Enforced (kit)** A marked endpoint without `Idempotency-Key` is 400 `FIELD_REQUIRED`; a key that is not 1–255 characters of `[A-Za-z0-9_-]` is 400 `FIELD_INVALID`; a `public` route that takes `IdempotencyKey` refuses the start (`IdempotencyIntegrationTest`, `IdempotencyRouteCheckTest`). (accepted: P44)`
  - §8: `**Enforced (kit)** The same key with another request is 422 `IDEMPOTENCY_KEY_REUSED`; a key whose first request still runs after 5 s is 409 `IDEMPOTENCY_IN_PROGRESS` (`IdempotencyIntegrationTest`). (accepted: P44)`
  - §9: `**Convention** In a marked use case `IdempotencyPort.claim(key)` is the first call inside its `@Transactional` method and `complete(…)` the last; a replay re-reads the resource through the owner-scoped read and writes nothing. (accepted: P44)`
  - §9: `**Enforced (kit)** A transaction that claimed a key and did not complete it fails before commit and rolls back; only committed results are remembered (`IdempotencyIntegrationTest`). (accepted: P44)`
  - §9: `**Enforced** Only the kit touches `idempotency_key` (`ArchitectureTest.idempotency_store_is_the_kits`; violation fixture `idempotency_store_is_the_kits`); the table is a stated exception to the table rules: no UUIDv7 id, no audit columns, no `deleted_at`. (accepted: P44)`

  Regenerate `RULES.md`.
- [ ] **Step 4: Run the checks:**
  - `bash scripts/build-sample.sh`, `--functional` and `--stack servlet`;
  - `bash scripts/build-sample.sh --up` and `--stack servlet --up` (Docker);
  - `check-skill.sh all`.

  Expected: all `ok`; the smoke log shows `SMOKE OK`.
- [ ] **Step 5: Commit** `feat(skill): P44 accepted — templates mark the create endpoint idempotent; guide §6, §8, §9`.

### Task 12: The cached client (P45, the cache half)

**Files:**
- Create `kit/common/src/main/java/{{rootPath}}/core/cache/CacheSettings.java`:

```java
public record CacheSettings(String name, long maxSize, Duration expireAfterWrite, Duration serveStaleFor) {
    public static final Duration DEFAULT_SERVE_STALE_FOR = Duration.ofHours(1);
    /** name: [a-z0-9-]+. Reads elioo.cache.<name>.max-size, .expire-after-write (both required:
     *  IllegalStateException "Cache setting missing: elioo.cache.<name>.<property> (GUIDE §9: every cache declares its size and expiry)"),
     *  .serve-stale-for (default 1h). */
    public static CacheSettings from(Environment environment, String name);
}
public record CacheEntry<V>(V value, Instant writtenAt) { }   // same folder
```

- Servlet:
  - create `kit/servlet/src/main/java/{{rootPath}}/core/cache/CachedLookup.java`;
  - create `CachedLookups.java` (`@Component`);
  - create `TransientErrors.java`. Transient means `ResourceAccessException`,
    `HttpServerErrorException`, `CallNotPermittedException` or `TimeoutException`, anywhere in the
    cause chain.
- Reactive:
  - create `kit/reactive/src/main/java/{{rootPath}}/core/cache/ReactiveCachedLookup.java`;
  - create `ReactiveCachedLookups.java` (`@Component`);
  - create `TransientErrors.java`. Transient means `WebClientRequestException`, a
    `WebClientResponseException` with a 5xx status, `CallNotPermittedException` or
    `TimeoutException`.
- Approach, both stacks:
  - A Caffeine cache of `CacheEntry` with `maximumSize`, expiry after write of
    `expireAfterWrite + serveStaleFor`, a `Ticker` read from the injected `Clock`, and
    `recordStats()`. The reactive one is an `AsyncCache` adapted with `Mono.fromFuture`, with
    nothing blocking.
  - An entry younger than `expireAfterWrite` is fresh.
  - Otherwise load. A present result is stored; empty is returned and not stored. A transient
    failure with an entry younger than `expireAfterWrite + serveStaleFor` returns that entry's
    value and increments `cache.stale.served` (tag `cache=<name>`); any other failure is rethrown.
  - Metrics come from `CaffeineCacheMetrics.monitor(registry, cache, name)` plus the stale
    counter.
- Modify both `kit/<stack>/gradle/service.build.gradle`: add
  `implementation 'com.github.ben-manes.caffeine:caffeine'   // in-process caches in outbound adapters (§9, P45)`
  (BOM-managed). Copy the same blocks verbatim into §2 of `guide/02-gradle.md`.
- Modify both `templates/<stack>/main/adapter/out/api/{{Remote}}ClientAdapter.java`. Add a
  comment block above `fetchSince`, "To cache this call (GUIDE §9, Caching and read models)",
  showing:
  - the constructor taking `CachedLookups`;
  - `cachedLookups.create("<remote>")`;
  - the `get(key, k -> …)` call wrapping the breaker call;
  - the two required property lines, with `5m` and an example size;
  - the rule that the comment at a real cache says what it caches and why it may be that stale.

  The cache is off by default: no code changes.
- Tests:
  - `kit/servlet/src/test/java/{{rootPath}}/core/cache/CachedLookupTest.java` and
    `CachedLookupsTest.java`;
  - `kit/reactive/src/test/java/{{rootPath}}/core/cache/ReactiveCachedLookupTest.java` and
    `ReactiveCachedLookupsTest.java`.

  Each uses a mutable test `Clock` and a `SimpleMeterRegistry`.
- Modify `guide/09-persistence.md`:
  - `### Caching and read models`, shared, holds:
    - the rule: events consumed → a read model (messaging, P45's other half, a later section);
      otherwise a cached client; must never be stale → neither;
    - where the cache lives;
    - the three properties;
    - stale on error, and what is never cached;
    - personal data in memory only;
    - no service reads another's Redis or database.
  - `#### Cached client` under `### Reactive` and `### Servlet` holds the usage snippet.
  - Rules.
- Modify `skills/elioo-java-style/decisions.md` for P45:
  - `Status: accepted`, `Decided: 2026-12-04`;
  - a `Spec:` line naming both `docs/superpowers/specs/2026-12-04-cached-client-design.md` and
    `docs/superpowers/specs/2026-12-04-messaging-design.md` (read models).
- Modify `scripts/check-skill.sh`:
  - §2's phrase list is unchanged;
  - §9 phrases gain `CachedLookup`, `serve-stale-for` and `read model`;
  - the new files go into the kit lists;
  - `check_templates` checks that both `{{Remote}}ClientAdapter.java` contain `CachedLookups`.
- Regenerate `RULES.md`.

**Interfaces (Produces):**

```java
// servlet
public final class CachedLookup<K, V> {
    public Optional<V> get(K key, Function<? super K, Optional<V>> load);
}
public class CachedLookups {   // @Component
    public CachedLookups(Environment environment, Clock clock, MeterRegistry meterRegistry);
    public <K, V> CachedLookup<K, V> create(String name);
}
// reactive
public final class ReactiveCachedLookup<K, V> {
    public Mono<V> get(K key, Function<? super K, Mono<V>> load);   // empty Mono: not cached
}
public class ReactiveCachedLookups {   // @Component
    public ReactiveCachedLookups(Environment environment, Clock clock, MeterRegistry meterRegistry);
    public <K, V> ReactiveCachedLookup<K, V> create(String name);
}
```

- [ ] **Step 1: Write the failing tests** (both stacks, under the same names):
  - **`[Reactive]CachedLookupTest`.** Settings are max-size 2, expire 5 min and stale 1 h; the
    loader is a counting stub.
    - `missThenHit`: two gets give one load; `cache.gets` shows `result=miss` 1 and `result=hit` 1.
    - `expiresAfterWrite`: advance the clock 5 min + 1 s → the loader runs again.
    - `staleServedWithinWindowWhenRemoteFails`: advance 10 min; the loader throws
      `ResourceAccessException` (reactive: `WebClientRequestException`) → the old value comes back,
      and `cache.stale.served{cache=device-hub}` is 1.
    - `failsAfterTheStaleWindow`: advance 1 h 5 min 1 s; the loader throws → it is rethrown.
    - `emptyIsNotCached`: an empty result → the next get loads again.
    - `errorsAreNotCached`: a 404 (`HttpClientErrorException.NotFound` / a
      `WebClientResponseException` with 404) is rethrown, and the next get loads again.
    - `nonTransientErrorNeverServesStale`: a stale entry and a 404 → rethrown.
    - `sizeIsBounded`: three keys, then `cleanUp()` → the estimated size is at most 2.
    - `metricsArePresent`: `cache.gets`, `cache.size`, `cache.evictions` and `cache.stale.served`
      tagged with the name.
  - **`[Reactive]CachedLookupsTest`** (`ApplicationContextRunner`, a bean calling
    `create("device-hub")`):
    - `missingMaxSizeRefusesStart`: the message equals the one in the Interfaces block, for
      `max-size`.
    - `missingExpiryRefusesStart`.
    - `staleWindowDefaultsToOneHour`.
    - `badNameIsRefused`: `"Device Hub"`.
- [ ] **Step 2: Run them and see them fail.** Both `--kit-only` builds fail to compile.
- [ ] **Step 3: Implement the code, the build lines, the §2 blocks, the template comments, the
  guide and the decision.** The rules:
  - `**Enforced (kit)** Every cache declares its size and expiry: `elioo.cache.<name>.max-size` and `.expire-after-write` are set, or the service refuses to start naming them (`CachedLookupsTest`). (accepted: P45)`
  - `**Enforced (kit)** Errors, not-found and empty results are never cached; a stale value is served only for a transient failure, within `serve-stale-for` (default 1 h), and counted (`CachedLookupTest`). (accepted: P45)`
  - `**Convention** A cache lives inside the outbound adapter (`adapter/out/api/<Remote>ClientAdapter`), never in the port or the application layer; a comment at it says what it caches and why it may be that stale. (accepted: P45)`
  - `**Convention** Data many services need: a read model where the service consumes its events, a cached client where it does not, neither where it must never be stale. No service reads another service's Redis or database; personal data is cached in memory only. (accepted: P45)`

  Regenerate `RULES.md`.
- [ ] **Step 4: Run the checks.** Run both `--kit-only` builds, both full builds, `--functional`
  and `check-skill.sh all`. The guide part compares the §2 blocks with the kit. Expected: all
  `ok`.
- [ ] **Step 5: Commit** `feat(skill): P45 accepted — the cached client on both stacks; guide §9 Caching and read models`.

### Task 13: Skill text, README and final verification

**Files:**
- Modify `skills/elioo-java-style/SKILL.md`, net zero lines (it must stay at 200 or fewer).
  - The `[servlet]` Never line drops "or a pool left at a library default".
  - The untagged `findById` Never line ends "…, a second exception handler, or a pool or cache
    left at a library default".
  - Job 2's "Also" cell names the idempotent create ("`templates/common/` + `templates/<stack>/`;
    the create endpoint takes `IdempotencyKey`").
- Modify `skills/elioo-java-style/kit/README.md`:
  - the integrationTest row names `base/` on both stacks, plus `idempotency/` and the database and
    page-size tests;
  - the resources row says the changelog has two kit changesets (schema, `idempotency_key`);
  - "Differences from the source repos" gains bullets for:
    - the reactive pool rule (P36);
    - the page cap (P39);
    - reads across owners (P40) and the locking reads;
    - roles from a claim path;
    - `core/idempotency` (P44);
    - `core/cache` (P45).
- Modify `README.md`:
  - the layout line reads "(P1–P46)";
  - the "Waiting for a decision: P36 …" bullet is replaced by one saying P36 to P40 were accepted
    and built on 2026-12-04;
  - a new bullet covers `Idempotency-Key` (P44) and the cached client (P45), linking both specs;
  - the line that the demos build green and are unchanged by this work.
- Modify `skills/elioo-java-style/decisions.md`. Check, without adding fields, that P36 to P40 read
  `Status: accepted` with `Decided: 2026-12-04`, as they already do. Their guide rules now carry
  `(accepted: P36)` to `(accepted: P40)`, which is the repo's mark that a decision is in the
  guide. `## Next id: P47` is unchanged.

- [ ] **Step 1: Make the text changes,** then run `wc -l skills/elioo-java-style/SKILL.md`.
  Expected: 200 or fewer.
- [ ] **Step 2: Check the decisions.** Run
  `grep -c '(accepted: P3[6-9])\|(accepted: P40)\|(accepted: P4[45])' skills/elioo-java-style/RULES.md`.
  Expected: at least one line for each of P36, P37, P38, P39, P40, P44 and P45; check each id with
  its own grep.
- [ ] **Step 3: Run the full verification:**
  - `bash scripts/check-skill.sh all` → seven `ok` lines;
  - `bash scripts/build-sample.sh`, `--functional`, `--kit-only`, `--up` →
    `ok   sample full|functional|kit-only …`, `ok   sample --up`;
  - `bash scripts/build-sample.sh --stack servlet`, `--stack servlet --kit-only`,
    `--stack servlet --up` → all `ok`;
  - every violation fixture on both stacks →
    `ok   sample --violation …` for each:
    `for s in reactive servlet; do for r in $(ls tests/sample/violations/common) $(ls tests/sample/violations/$s); do bash scripts/build-sample.sh --stack $s --violation $r || exit 1; done; done`.
    `functional`-only rules do not exist, so every fixture runs on its stack.
  - `(cd demo && ./gradlew build)` and `(cd demo-servlet && ./gradlew build)` → `BUILD SUCCESSFUL`.
    They are unchanged by this plan.

  Report the test counts against Task 1's baselines; each must be higher.
- [ ] **Step 4: Commit** `docs(skill): SKILL.md, README and kit README for the kit foundations (P36–P40, P44, P45)`.

Then a whole-branch review: superpowers:requesting-code-review, against the five specs and this
plan.

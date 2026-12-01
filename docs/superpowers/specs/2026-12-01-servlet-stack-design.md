# A second stack for elioo-java-style: Spring MVC + virtual threads (design)

Date: 2026-12-01. Status: draft for Tanvir's approval.
Amends: [2026-11-18-elioo-java-style-design.md](2026-11-18-elioo-java-style-design.md) and the
team decisions of [2026-11-21](2026-11-21-team-review-decisions.md).
Evidence: the performance comparison measured 30 Nov 2026. Its summary, raw CSVs and benchmark
sources are committed under `docs/evidence/2026-11-30-reactive-vs-virtual-threads/` (the claude.ai
page https://claude.ai/artifact/GnrDSAHwpm7b2X25KPhmAi is private, so the repo copy is the one the
skill links to).

## 1. Intent

The skill today writes one stack: reactive (WebFlux, R2DBC). Measurements on Tanvir's own
stack showed that for services that mostly read the database and call other APIs, Spring MVC on
virtual threads with JDBC performs the same or better, with simpler code:

- database reads: JDBC on virtual threads did 1.1–1.6× the throughput of R2DBC, same CPU;
- API calls at normal load: a tie; at thousands in flight, reactive kept ~30% better CPU and memory;
- what moved the numbers most was the HTTP client (JDK client vs Reactor Netty) and the pool sizes,
  not the concurrency model.

So the skill gains a **second stack, "servlet"**, beside the reactive one. For a new service the
skill asks which stack to use; everything that does not depend on the stack stays one shared rule.
The reactive stack stays exactly as it is, except one accepted version change (P34, §4.4).

## 2. Goals, non-goals, anti-goals

**Goals**

1. One skill holds both stacks. Every rule that does not depend on the stack exists once.
2. A servlet stack with the same guarantees as the reactive one: same layout, envelope, errors,
   logging and personal-data rules, security modes, role routes, owner-scoped persistence,
   auditing, Liquibase, tests, build gates and Docker/CI shape.
3. The skill asks the stack for a new service, and detects it in an existing repo.
4. The servlet kit and templates are proven the way the reactive ones are: rendered and built by
   the harness, with a violation fixture that fails the build for every new enforced rule.
5. The appointment demo is rebuilt on the servlet stack as `demo-servlet/`, with the same API and
   the same behaviour, built and run like the reactive demo.
6. Both kits move to Java 25 (servlet by design, reactive by P34).

**Non-goals**

- Messaging. It is the next topic and will be designed for both stacks after this lands.
- Migrating existing services, or JPA support beyond today's stack guard.
- Functional (router/handler) endpoints on the servlet stack. Controllers only.
- Changing any reactive rule, kit class or template behaviour, other than the Java version (P34)
  and moving reactive files under `reactive/` paths.
- GraalVM native images.

**Anti-goals** (failure even if it builds)

- A shared rule written twice, in two places that can drift.
- A servlet stack that is quietly weaker than reactive on security, ownership, auditing or
  personal data.
- Unbounded pools: a servlet service whose database pool or HTTP-client pool is left at a default
  nobody chose. With virtual threads there is no 200-thread cap, so the pools are the only brakes.
- The JDK `HttpClient` as the default outbound engine (it used twice the CPU in the measurements).
- Any change in behaviour of the reactive kit beyond P34.

## 3. Constraints: fixed decisions that apply to both stacks

Nothing below is reopened. The servlet stack implements each of them in servlet form.

| Decision | What it fixes |
|---|---|
| D1 | `ApiResponse` envelope with an RFC 9457 `ProblemDetail` inside, `application/json`; Spring's own errors keep their status, code `HTTP_<status>` |
| D2, P16, P29 | Time types by job; "now" only from the injected `Clock`; ArchUnit bans clock-free `now()` and friends |
| D3 | Library behaviour changed by property, then extension point |
| D4, P20, P23 (rejected) | `elioo.security.mode` standard/strict/trust-gateway; JWT verified locally; route role segments need their role; deny by default; startup check for unlisted roles; trust-gateway keeps a WARN only |
| D5, D6, P22 | Always-valid final domain, `create(…)`/`restore(…)`, final fields, no setters; `restore` only from persistence; records for DTOs |
| D7, D16 | DTOs in `application/port/in/dto`; no web types in `application`; slices share use cases and DTOs, never domain |
| D8 | `@Transactional` on the application service method that is one unit of work |
| D9 | MapStruct with unmapped targets as errors |
| D10, D11 | UUIDv7 ids in `uuid` columns; Spring Data auditing; audit columns NOT NULL, no default |
| D12, P13 | Formatted Liquibase SQL with `--changeset` and `--rollback`; no `IF NOT EXISTS` on tables/indexes |
| D13, D14, P18 | Logs to console and rotated JSON files on a mounted volume, capped; fixed multi-stage non-root Dockerfile |
| D17 (amended), P30, P32, P33 | No personal or health data in log lines (stack traces keep messages); `sub` is opaque; no health-record field logged, enums included; no personal data in URLs |
| D18 | Trace ids and `userId` on every log line; client trace id accepted only if safe |
| D19 | Stack guard for repos the guide does not cover (now: servlet + JPA, see §5.2) |
| D20 | Confirmed defects fixed at once, failing test first |
| P14, P21 | No `findById`/`findAll`/`deleteById`; owner-scoped repositories for owned entities; filter allow-lists |
| P17 | Constraint violations logged by name, mapped to `CONFLICT`, driver exception dropped |
| P25, P26, P27 | Guide split per section with a generated `RULES.md`; held-out behaviour scenarios, three runs, separate grader; `decisions.md` is the binding record |

## 4. Approaches considered, and what Tanvir chose

### 4.1 How the skill holds two stacks — chose A

| | Option | Trade-off |
|---|---|---|
| **A (chosen)** | One skill, shared guide; stack-specific parts side by side; `kit/` and `templates/` split by stack | Shared rules exist once and cannot drift; sections grow longer |
| B | Two skills (reactive unchanged + a servlet copy) | Reactive literally untouched, but every shared rule lives twice and drifts |
| C | Shared core skill + two thin stack skills | Clean, but one task needs two skills loaded together |

### 4.2 Data access for the servlet stack — chose Spring Data JDBC + `JdbcClient`

| | Option | Trade-off |
|---|---|---|
| **A (chosen)** | Spring Data JDBC for repositories, `JdbcClient` for SQL the criteria API cannot express | Same relational mapping as Spring Data R2DBC (`@Table`, `@Column`, `Persistable`, auditing, `Criteria`/`Query`), so the base layer and owned repositories port almost line for line; SQL stays explicit |
| B | JPA / Hibernate | Familiar and rich, but its managed entity graph and dirty tracking go unused when the domain is separate from the entity (D5, D9), while its costs (session, flush, lazy loading, N+1) remain |
| C | Plain `JdbcClient` only | Thinnest, but auditing, live-row filtering and owner scope all hand-written |

### 4.3 Java version for the servlet stack — chose Java 25

Java 21 pins a virtual thread blocked inside `synchronized` to its carrier (the Netflix stall);
Java 24 removed that (JEP 491), and 25 is the current LTS. Performance was the same on 21 and 25
in the public benchmark. A "never `synchronized`" rule could not be kept by third-party libraries.

### 4.4 Java version for the reactive stack — P34, accepted 2026-12-01

The reactive kit was on Java 21 by carry-over, never by decision (D15 decided Boot 4, not Java).
Moving it to 25 gives one toolchain, one base image and one CI setup for both stacks, a longer
support window, and opt-in compact object headers (JEP 519). Its code and rules do not change.

### 4.5 How the servlet stack is proven — chose B

| | Option | Trade-off |
|---|---|---|
| A | The harness renders and builds the servlet kit and templates, with violation fixtures | Same proof as reactive |
| **B (chosen)** | A, plus the appointment demo rebuilt on the servlet stack as `demo-servlet/` | ~a third more work; a real feature built end to end is where template gaps show up (the reactive demo found four) |

### 4.6 Calls made in the conversation, stated to Tanvir

- **Server: Tomcat.** No measurable difference at the expected loads; Tomcat only struggled with
  20,000+ simultaneous new connections, which a gateway absorbs.
- **HTTP client: `RestClient` on Reactor Netty** (`ReactorClientHttpRequestFactory`), with the
  connection pool and timeouts set by properties. Measured: half the CPU of the JDK client, and
  ~19k vs ~11k requests/s at high load. The JDK client is not the default; Reactor Netty's own
  default pool (~500 connections, measured) is not left as is either.

## 5. Design

### 5.1 Choosing the stack

**New service.** Before copying any kit, the skill asks the user which stack, with a one-line
description of each and a link to the committed evidence (`docs/evidence/…`); it does not pick
silently. Its answer is recorded in the
repository's root `CLAUDE.md` (`elioo stack: servlet` or `elioo stack: reactive`) so later sessions
read it instead of asking again.

**One stack per repository (Tanvir, 2026-12-01).** A single-service repo or a whole multi-module
platform picks one stack. The platform's future shared starters (§1, §3: `web-starter`,
`db-starter`, …) are written for that stack only. Adding a service to a platform repo never asks
again: it reads the stack from the root `CLAUDE.md`. Mixing stacks in one repository is not
supported; if a real platform ever needs it, that is a new decision (stack-neutral `core-commons`
plus a starter set per stack, detection per service directory).

**Existing repo.** Detected from the build, in this order:

| The build has | Stack the skill applies |
|---|---|
| `CLAUDE.md` names an elioo stack | that stack |
| WebFlux (`spring-boot-starter-webflux`) and R2DBC | reactive |
| Spring MVC (`spring-boot-starter-webmvc`/`-web`) and Spring Data JDBC or plain JDBC, no JPA | servlet |
| Spring MVC with JPA (`spring-boot-starter-data-jpa`, `jakarta.persistence`) | the stack guard (D19): only stack-independent sections, no restructuring, findings reported |
| Boot 3, or no Spring Security | the version and security guard, unchanged |

The existing stack guard keeps its wording for the JPA case. Its rule "never add `Mono`, `Flux`,
WebFlux, R2DBC or the reactive kit" also applies to a servlet repo; the mirror rule "never add
blocking JDBC or `RestClient` calls to a reactive repo" is added.

### 5.2 Guide structure

- Section files keep their numbers (`guide/00…14`). A shared section stays as it is.
- A section with stack-specific content keeps its shared part first, then a `### Reactive` and a
  `### Servlet` subsection for what differs. Sections affected: §2 Gradle, §5 (blocking rule only),
  §6 inbound and security, §7 (how the trace id and `userId` reach every line), §8 (exception
  handler wiring), §9 persistence and HTTP client, §11 tests, §13 slice steps. §12 gains the
  servlet Dockerfile/catalog lines.
- **Rule tags.** Every rule in a `### Rules` list keeps its badge and, when it applies to one stack
  only, gains a tag right after the badge: `**Enforced** [reactive]` or `**Convention** [servlet]`.
  An untagged rule applies to both. `scripts/rules-index.py` keeps the tag in `RULES.md`;
  `check-skill.sh` checks that every stack-specific rule (one naming a stack-only type such as
  `Mono`, `R2dbc`, `JdbcClient`, `RestClient`, `WebFlux`, `ServerHttpSecurity`) carries a tag.
- `SKILL.md` gains the stack choice (§5.1); its "four jobs" table points to the section files for
  both stacks; its Never list splits into shared and per-stack lines.

### 5.3 Kit layout

```
kit/
  common/     classes and files that do not depend on the stack:
              ApiResponse, ApiMeta, PaginationMeta, ProblemDetail, ErrorCode, AppException,
              ErrorCodes, PiiMasker, Ids, Caller, SecurityMode, SecurityProperties, TraceIds,
              BaseDomain, ClockConfig, LoggingConfig, logback-spring.xml, Liquibase files,
              checkstyle configs, spotless.gradle, docker-compose.yml, CI workflow shape
  reactive/   today's reactive kit, minus what moved to common/ (no behaviour change)
  servlet/    the servlet kit (§5.4)
```

Each stack folder has its own `gradle/` (catalog, root and service build files), `Dockerfile`
(`eclipse-temurin:25-jre` for both after P34) and the stack-specific `src/` tree. A new service gets
`common/` plus one stack folder, rendered into the same paths a service has today. `kit/README.md`
says which folder goes where.

### 5.4 The servlet kit, piece by piece

Each reactive piece has a servlet counterpart with the same responsibility and the same tests.

| Concern | Reactive (today) | Servlet (new) |
|---|---|---|
| Who waits | Reactor on Netty | Virtual threads on Tomcat: `spring.threads.virtual.enabled=true`, Java 25 |
| Request filter | `IWebFilter` (WebFilter): trace id, MDC via Reactor context, one request and one response line | a `OncePerRequestFilter`: same trace-id rule (`TraceIds`), same two log lines, MDC put at the start and cleared in `finally` |
| Log context | `ContextPropagationConfig`, `spring.reactor.context-propagation=auto` | not needed: the MDC is thread-local and each request has its own virtual thread; Micrometer Tracing fills `traceId`/`spanId`; a filter after authentication puts `userId` |
| Security chain | `SecurityConfig` on `ServerHttpSecurity` | `SecurityConfig` on `HttpSecurity` (`SecurityFilterChain`): same three modes, same open paths, `requestMatchers("/api/*/*/<role>/**").hasRole(…)` per configured role, `public` open, deny everything else; audience required in standard/strict |
| Route-role startup check | `RouteRoleCheck` over WebFlux mappings | the same check over MVC `RequestMappingHandlerMapping` patterns |
| Caller | `CallerArgumentResolver` (WebFlux) | `HandlerMethodArgumentResolver` for MVC, from `SecurityContextHolder` |
| Security errors | `SecurityErrorWriter` on `ServerHttpResponse` | the same envelope written to `HttpServletResponse` |
| Revocation (strict) | `TokenRevocationCheck` returns `Mono<Boolean>` | a servlet interface returning `boolean`; strict mode refuses to start without a bean |
| Trust-gateway | WebFlux authentication filter | a servlet filter reading the same headers |
| Exception handling | `GlobalExceptionHandler` (WebFlux) + `LastResortErrorHandler` (WebExceptionHandler) | `GlobalExceptionHandler` (`@RestControllerAdvice`, MVC types: `MethodArgumentNotValidException`, `HandlerMethodValidationException`, `MethodArgumentTypeMismatchException`, `NoResourceFoundException`, `HttpRequestMethodNotSupportedException`, `HttpMediaTypeNotSupportedException`, `ErrorResponseException`) and a last-resort path for errors raised in filters, all answering in the envelope with the same log rules |
| Base repository | `GenericRepository` (`Repository` + `save`), `BaseRepositoryCustomImpl` on `R2dbcEntityTemplate` | the same interfaces without `Mono`/`Flux`; implementation on `JdbcAggregateTemplate` (`selectOne`, `findAll(Query)`, `count(Query)` with the same live-row `Criteria`) |
| Partial update `update(id, fields)` / `updateOwned` | `R2dbcEntityTemplate.update(Query, Update)` | `JdbcAggregateTemplate` has no criteria-based partial update, so the base class builds the `UPDATE` with `JdbcClient`: every key resolved to a column through the entity mapping (unknown keys and audit columns refused), values bound, `updated_at`/`updated_by` stamped from the same providers, `WHERE id = ? [AND owner = ?] AND deleted_at IS NULL`; zero rows is `NOT_FOUND` |
| Owned repositories | `OwnedRepository`, `OwnedRepositoryCustomImpl` (P21) | the same API, synchronous |
| Dynamic filters | `DynamicCriteriaBuilder` with allow-lists | unchanged logic, shared `Criteria` API; moves to `common/` if it compiles against both |
| Auditing | `@EnableR2dbcAuditing`, `ReactiveAuditorAware` | `@EnableJdbcAuditing`, `AuditorAware<String>` from `SecurityContextHolder`, `DateTimeProvider` from the `Clock` |
| Transactions | `@Transactional` (D8) over R2DBC | `@Transactional` over the `DataSource` |
| Database pool | r2dbc-pool | HikariCP; `maximum-pool-size` set explicitly in `application.properties` from an environment variable with a stated default (20), with a comment pointing to §9's pool rule (§5.4a); the service refuses to start if it is unset |
| HTTP client | `WebClient` on Reactor Netty | a `RestClient.Builder` bean on `ReactorClientHttpRequestFactory` with a named `ConnectionProvider`: max connections, pending-acquire limit, connect and response timeouts from `elioo.http-client.*` properties with stated defaults; every outbound adapter keeps its timeout and Resilience4j circuit breaker (P6), in the synchronous form |
| Tests | `StepVerifier`, `@WebFluxTest` + `WebTestClient`, `mockJwt()` | plain AssertJ, `@WebMvcTest` + `MockMvcTester`, `jwt()` post-processor; integration tests on a real port with real signed tokens (`TestJwts`) and Testcontainers Postgres, as today |
| Proof of the log context | `LogContextIntegrationTest` | the same test against the servlet stack (trace id, `Trace-Id`, `userId` on every line, nothing leaks to the next request) |

### 5.4a The pool rule (new in §9, agreed 2026-12-01)

Added to §9's `### Rules`:

- **Enforced (kit) [servlet]: every pool size is set on purpose, never left at a library default.**
  The database pool (HikariCP `spring.datasource.hikari.maximum-pool-size`) and the HTTP-client
  pool (`elioo.http-client.max-connections`, `pending-acquire-max-count`, `connect-timeout`,
  `response-timeout`) are each set in `application.properties` from an environment variable with a
  stated default. A kit startup check refuses to start when any of them is not set explicitly in
  the environment's property sources, the same way standard mode refuses to start without a JWT
  audience. One violation fixture per pool proves it.
- **Convention [servlet]: database pool size.** Start near the database server's CPU cores × 2.
  The pools of all replicas of all services on one database together stay below PostgreSQL's
  `max_connections`, with headroom for migrations and admin sessions. Measure, then adjust.
- **Convention [servlet]: HTTP-client pool size.** No more connections than the downstream service
  can serve, plus a pending-acquire limit so queued calls fail fast instead of waiting forever.

Why: with virtual threads there is no 200-thread cap, so the pools are the only brakes. The
evidence (§5.10) shows the pool size moved throughput more than the stack did (JDBC pool 5 → 20:
8.9k → 11.9k rps; default `WebClient` pool vs raised: 4.9k → 9.2k rps).

The same rule for the reactive stack (R2DBC pool, `WebClient` pool) is proposal P36 (§5.11), not
part of this work, since the reactive stack changes only through a decision.

### 5.5 Enforcement on the servlet stack

- **Unchanged:** every shared ArchUnit and Checkstyle rule (layout, suffixes, domain purity, web
  types, final fields, `restore`, records, clock, owned repositories, unfiltered reads, slices).
- **Not applied:** the reactive blocking-call Checkstyle rule (blocking is the servlet model).
- **New `[servlet]` rule:** no `reactor.core.publisher` type (`Mono`, `Flux`) in servlet
  application code outside the HTTP-client configuration (ArchUnit), with its violation fixture.
- **New `[servlet]` rule:** pools set explicitly (§5.4a), a kit startup check with its fixtures.
- **New `[reactive]` rule:** none, other than the existing ones.
- Every new enforced rule gets a violation fixture under the harness, as P20–P29 did.

### 5.6 Templates

```
templates/
  common/    domain + type enum, request/response DTOs, MapStruct entity and response mappers,
             changeset + master include, domain test, mapper test
  reactive/  today's stack-specific templates (use case, ports, service, controller, functional
             router/handler, persistence adapter, repository + Impl, client adapter, service and
             controller tests, integration tests)
  servlet/   the same set without functional router/handler, with plain return types
```

Placeholders and `templates/README.md` stay one shared table.

### 5.7 Proof

- `scripts/build-sample.sh` takes `--stack reactive|servlet` (default reactive, so today's calls
  keep working) with the existing modes (`--kit-only`, full, `--functional` reactive only,
  `--violation <rule>`, `--up`). Violation fixtures live in `tests/sample/violations/<stack>/<rule>/`;
  shared rules have a fixture under each stack.
- `scripts/check-skill.sh` checks both kits and template sets, the rule tags (§5.2) and that
  `common/` holds nothing stack-specific.
- `tests/sample/values.env` stays one file.
- After P34, the reactive harness runs on Java 25 and must stay green with every existing fixture.

### 5.8 The servlet demo

- `demo-servlet/`: the appointment service rendered from `common/` + `servlet/`, with the same
  three slices (patient, doctor, appointment), the same endpoints, error codes, changesets,
  `rest.http`, ownership rules, compare-and-set status changes and test scenarios as `demo/`.
- Verified the same way: `./gradlew clean build` (unit, ArchUnit, Testcontainers), then run against
  compose Postgres and the mock issuer with the same curl flow, and the log files searched for
  personal data.
- Gaps the demo finds in the servlet kit or templates are fixed under D20 and listed in the result.
- `demo/` (reactive) is re-rendered on Java 25 after P34 and must stay green.

### 5.9 Behaviour tests (P26)

- Tuning set: new-service scenario that must ask for the stack; a servlet new-slice scenario on a
  generated servlet `kit-service`; an MVC + JPA repo that must stay under the stack guard.
- Held-out set: one new servlet scenario, written before any run, three runs, separate grader.

### 5.10 Evidence in the repo

`docs/evidence/2026-11-30-reactive-vs-virtual-threads/`: a `README.md` summarising the method and
results (the page's content as Markdown), the two runs' and the pool tests' CSVs, and the benchmark
sources (four small apps, load generator, runner scripts). `SKILL.md` and §0 link to the README.

### 5.11 Records

- `decisions.md`: P34 (reactive kit to Java 25) and P35 (a second, servlet stack, with the choices
  of §4) are recorded as accepted on the date Tanvir approves this document, with a link to it.
  `## Next id` advances. No guide section changes before that approval.
- `decisions.md` also records **P36 (proposed, lean accept):** apply the pool rule of §5.4a to the
  reactive stack (R2DBC pool and `WebClient` connection pool set explicitly, startup check,
  fixtures). It stays proposed until Tanvir accepts it; nothing in the reactive kit changes for it
  in this work.
- The guide sections named in §5.2 change in the same commits as the decisions they carry.
- `README.md` describes both stacks.

## 6. Left to the builder

Settled as the builder's call (raised by the design review):

- `ArchitectureTest` and `checkstyle.xml` live in each stack's kit folder when they differ, in
  `common/` when they don't; fixture repos under `tests/sample/fixtures/` are split per stack the
  same way.
- A build that mixes WebFlux and MVC, or R2DBC and JDBC, falls back to the stack guard.

- Exact class names and packages inside `kit/servlet/` where they do not mirror reactive ones.
- How errors raised in servlet filters reach the envelope (a filter-level handler or an
  `ErrorController`), provided an integration test proves 404 no-route, 405, 415 and a filter error
  all answer in the envelope with the right status and no stack trace in the body.
- Which reactive classes move to `common/`: the rule is "compiles against neither WebFlux nor
  servlet APIs and has no `Mono`/`Flux`".
- The `RestClient` Resilience4j wiring, provided timeout and open-circuit paths are tested with
  WireMock as P6 requires.
- Default values for `elioo.http-client.*` (each stated in the property file with its reason).
- CI: one workflow per stack in the kit (the workflow a generated service gets). The skill repo
  itself has no CI (my call): its harness runs locally on demand, as today.

## 7. Risks

- **Spring Data JDBC criteria support** must cover the base layer's reads (`Query` with `Criteria`,
  sort, paging, count). If a gap appears, the base class uses `JdbcClient` for that read, with the
  same live-row and owner rules, and the gap is recorded under D20.
- **JDK 25 locally:** not installed today; the Gradle toolchain must download it, or it is installed
  once.
- **Virtual-thread pinning in native frames** remains possible on Java 25; no known library on this
  stack does it on the hot path.
- **Two stacks double the proof time** of the harness; acceptable, since it runs on demand.

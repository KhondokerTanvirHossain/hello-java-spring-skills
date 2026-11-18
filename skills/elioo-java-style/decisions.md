# Decisions

The record of every improvement proposed to the guide and Tanvir's verdict on it.
`GUIDE.md` holds what has been accepted; this file holds why, and what was turned down.

## How proposals work

The guide is what Tanvir has accepted. The skill writes code as the guide says and never
applies an improvement he has not accepted.

**Where the line is**

- Code the task touches is written or corrected to match the guide. That is applying the
  guide, not improving it.
- A guide violation **outside** what the task touches is reported as a finding, not fixed.
- Anything **beyond** the guide (a new rule, a different pattern, a library) is proposed
  and never applied.
- "Make this better" means: fix guide violations in that code, and propose everything else.
- A review reports; it fixes only when asked.

**Making a proposal**

1. Read this file first. If the same change was **rejected**, do not propose it again;
   say that it was rejected and quote the reason. If it is already **proposed**, point to
   that entry instead of adding a second one.
2. Add an entry with the id on the `## Next id` line, then increase that line by one.
3. Fill every field: `Status: proposed`, `Decided:` left as `-` (it is set when Tanvir
   decides), `Proposed:` today's date, `Evidence:` file and line, `Today:` what happens now,
   `Change:`, `Cost:`, `Lean:` (accept or reject, and why), `Guide section:`.
4. Tell Tanvir in the reply: the id, the title and the lean, in one or two lines.

**When Tanvir decides**

- Accepted: `Status: accepted`, `Decided:` the date. The guide section named in the entry
  changes in the same commit, and the rule carries `(accepted: P<n>)`.
- Rejected: `Status: rejected`, `Decided:` the date, `Reason:` his reason. The entry stays
  for good, so the same change is never proposed again.

Verdicts may also be given on the visual page
(https://claude.ai/artifact/9KxgLNvEkKF6bm1VpbY1q4). This file is the record the skill
reads; the page is optional and is synced on request.

---

## P1 The request filter logs header names, never header values

Status: accepted
Decided: 2026-11-18
Evidence: `core/filters/IWebFilter.java:56-73` (user-management). Every request was logged at
INFO with `request.getHeaders()`.
Today: the Authorization bearer token and the identity header value (a doctor's mobile number)
reached every log file.
Change: one line per request and one per response: method, path, header names, content type;
status and duration. No values.
Cost: the multi-line block goes away; anyone who greps for the old text updates the search.
Lean: accept. A live leak, not a style preference.
Guide section: 7

## P2 Exception details carry ids, never personal data

Status: accepted
Decided: 2026-11-18
Evidence: `ChamberService.resolveDoctor` and `GlobalExceptionHandler.handleAppException`
(user-management).
Today: `"User not found with username: " + username` was thrown and the handler logged
`ex.getMessage()`. The mobile number was logged and the detail could reach the response.
Change: throw `AppException(ErrorCode.X)` or a detail with ids only; log the masked username
at the throw site. A unit test on the handler asserts the detail never contains the input.
Cost: a one-time sweep of existing throw sites.
Lean: accept.
Guide section: 8

## P3 Integration tests in their own suite, still in check

Status: accepted
Decided: 2026-11-18
Evidence: `build.gradle`; unit and Testcontainers tests shared the `test` task.
Today: `./gradlew test` needs Docker and runs everything; there is no fast, Docker-free loop.
Change: a `jvm-test-suite` named `integrationTest` (`src/integrationTest/java`) that `check`
depends on. `./gradlew test` stays fast; `./gradlew build` still runs both.
Cost: moving files and one Gradle block.
Lean: accept.
Guide section: 2, 11

## P4 One version catalog: gradle/libs.versions.toml

Status: accepted
Decided: 2026-11-18
Evidence: testcontainers 1.19.3 vs 2.0.3, modelmapper declared twice, postgres twice
(program-management).
Today: versions are typed per `build.gradle` and drift between repos and inside one file.
Change: every version lives in the catalog; build files say `libs.testcontainers.postgres`.
Cost: a mechanical change per repo.
Lean: accept for new repos; migrate old ones when their build is touched.
Guide section: 2

## P5 Publish core/ as shared starters instead of copying it

Status: accepted
Decided: 2026-11-18
Evidence: `core/` exists in at least five repos with drift: a masking annotation in two, a
Gson exclusion in one, different folder names.
Today: each repo has its own copy of the filters, exception handling, masking and base CRUD.
Change: `shared/core-commons`, `web-starter`, `observability-starter`, `db-starter` as real
auto-configured starters, published to GitHub Packages.
Cost: a package registry, versioned releases, and one migration per repo.
Lean: accept as the direction; start with web-starter (filter, MDC, handler).
Guide section: 3

## P6 Every outbound HTTP call has a timeout and a circuit breaker

Status: accepted
Decided: 2026-11-18
Evidence: the two appointment-service clients in user-management; pin-service's
resilience4j properties are inert.
Today: no timeout or breaker: a slow downstream holds the request open.
Change: every `*ClientAdapter` applies `.timeout(…)` and Resilience4j's
`CircuitBreakerOperator`; WireMock tests cover the timeout and open-circuit paths.
Cost: one dependency and a few lines per adapter.
Lean: accept.
Guide section: 9, 11

## P7 Integration cleanup reads tables from information_schema

Status: accepted
Decided: 2026-11-18
Evidence: `AbstractIntegrationTest.cleanupDatabase` (a hand-written DELETE list).
Today: a table added later is not cleaned unless someone remembers to add it.
Change: truncate every base table in the schema found by query, and fail if the query finds
none.
Cost: `TRUNCATE … CASCADE` needs the test user to own the tables (it does in Testcontainers).
Lean: accept.
Guide section: 11

## P8 Keep a masking annotation (@Sensitive) as a second safety net

Status: rejected
Decided: 2026-11-18
Evidence: a Gson `SensitiveTypeAdapterFactory` in program-management and an older
user-management.
Today: `PiiMasker` covers values logged deliberately. Nothing covers a whole DTO logged by
accident.
Change (rejected): mark personal-data fields `@Sensitive` and give DTOs a masked `toString`,
alongside `PiiMasker`.
Cost: two masking mechanisms, and Lombok's `@Data` `toString` has to be overridden everywhere.
Reason: Two masking mechanisms; "log ids, never objects" is simpler.
Guide section: 7

## P9 Log an error once, where it happens

Status: accepted
Decided: 2026-11-18
Evidence: `GlobalExceptionHandler` logged 5xx with the stack trace after the adapter already
had.
Today: one database failure printed two ERROR lines with two stack traces.
Change: the layer that catches the cause logs ERROR with it; the handler logs status, code and
path only, without the stack trace.
Cost: an error thrown outside any adapter needs its own log line at the throw site.
Lean: accept.
Guide section: 7, 8

## P10 updateByFilter is removed

Status: accepted
Decided: 2026-11-18
Evidence: `BaseRepositoryCustomImpl.updateByFilter` (lines 122-129) via a base controller's
`PATCH /update-by-filter` (user-management).
Today: the keys of `updateFields` were checked, but the keys of `filterCriteria` went into the
SQL text as column names unchecked, and the UPDATE also hit soft-deleted rows.
Change: remove the method and its endpoint. Updates go by id through `update(id, fields)`,
which resolves every key through the entity mapping and touches live rows only.
Cost: small; the controllers that extended the base controller are checked.
Lean: accept. Agreed in chat.
Guide section: 9

## P11 Base adapter and base service log ids at DEBUG, never whole objects

Status: accepted
Decided: 2026-11-18
Evidence: `BasePersistenceAdapter.update` / `getById`, `BaseService.updateByFilter`.
Today: `"Updating resource: {}"` logged the whole domain object at INFO; for a patient that
includes national ID, date of birth and address.
Change: log the entity name and id at DEBUG, and errors once with the cause (P9).
Cost: a few lines.
Lean: accept. Agreed in chat.
Guide section: 7, 9

## P12 ErrorCode becomes an interface in shared core-commons

Status: accepted
Decided: 2026-11-18
Evidence: needed once `core/` moves into shared starters (P5).
Today: each service has one concrete `ErrorCode` enum, which shared code cannot extend.
Change: core-commons declares `interface ErrorCode { String name(); int getHttpStatus();
String getMessage(); }`. `AppException` takes it; each service keeps its own enum. The
handler's base package and the problem URL become properties.
Cost: a rename per service when it adopts the starter.
Lean: accept. Agreed in chat.
Guide section: 3, 8

## P13 Liquibase files use formatted SQL headers

Status: proposed
Decided: -
Proposed: 2026-11-18
Evidence: the office changesets are plain SQL files included from `db.changelog-master.yaml`;
Liquibase then derives the changeset id and author from the file path, and nothing records a
rollback.
Today: no author, no explicit id, no rollback in the file.
Change: every changeset file starts with `--liquibase formatted sql`, then
`--changeset elioo:<yyyymmdd>-<slug>`, and ends each change with a `--rollback` line.
Cost: three header lines per file; existing files stay as they are (never edit an applied
file).
Lean: accept. The id and rollback live next to the SQL they describe.
Guide section: 10

## P14 ArchitectureTest bans findById/findAll outside core.base

Status: proposed
Decided: -
Proposed: 2026-11-19
Evidence: the source repos' ArchitectureTest has no rule for it; user-management's
`BasePersistenceAdapter.getById` used `findById` and returned soft-deleted rows.
Today: the kit's `GenericRepository` no longer exposes `findById`/`findAll`, but a repo whose
repositories still extend `R2dbcRepository` relies on review alone.
Change: an ArchUnit rule: no class outside `..core.base..` calls `findById`, `findAll` or
`deleteById` on a Spring Data repository.
Cost: one rule; existing callers fail the build until they move to `findLiveById` or
`selectByCriteria`.
Lean: accept for repos that keep `R2dbcRepository`; redundant with the kit's
`GenericRepository`.
Guide section: 9

## P15 HooksConfig restores the MDC on every signal, not only on subscribe

Status: proposed
Decided: -
Proposed: 2026-11-19
Evidence: user-management `core/config/HooksConfig.java:27-46` sets the MDC in `onSubscribe`
only; `onNext`, `onError` and `onComplete` pass straight through.
Today: a `doOnSuccess`/`doOnError` log line that runs on a different thread from the
subscription can print without `traceId`.
Change: set the MDC from the context map in `onNext`, `onError` and `onComplete` too (or move
to Reactor's automatic context propagation with Micrometer's context-propagation library).
Cost: a map copy per signal, or one dependency and a property.
Lean: accept after measuring: missing trace ids on outcome lines defeat the logging rules.
Guide section: 7

## P16 Services that check time take an injected Clock

Status: proposed
Decided: -
Proposed: 2026-11-19
Evidence: behaviour test 1 (2026-11-19), a medication-dose slice whose rule is "taken at most
5 minutes in the future": with `Instant.now()` in the service, the exact boundary could be
tested only in the database CHECK, not in the service unit test.
Today: services call `Instant.now()` directly.
Change: a `Clock` bean in `core/config`; services that apply a time rule inject it and call
`Instant.now(clock)`; unit tests pass `Clock.fixed(...)`.
Cost: one bean and a constructor parameter per time-checking service.
Lean: accept. Both directions of a time rule become testable at the boundary.
Guide section: 5, 11

## P17 Constraint violations are logged by constraint name, not exception text

Status: proposed
Decided: -
Proposed: 2026-11-19
Evidence: final review of the kit (2026-11-19). Adapters log ERROR with the exception (P9), and
PostgreSQL's message for a unique or foreign-key violation includes
`DETAIL: Key (column)=(value)`. On a table with a unique personal value (an identity or a
mobile number), that value reaches `error.log`.
Today: the stack trace and message of every database error are logged as they are.
Change: adapters map `DataIntegrityViolationException` / R2DBC integrity errors to an
`ErrorCode` (`CONFLICT`-style) and log the constraint name and ids only; other database errors
keep P9's log-with-cause.
Cost: one mapping per adapter (or one helper in `core/base`), and a test per constraint.
Lean: accept. It closes the one path where P9 and "never log personal data" collide.
Guide section: 7, 9

## Next id: P18

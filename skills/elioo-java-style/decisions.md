# Decisions

The record of every improvement proposed to the guide and Tanvir's verdict on it.
The guide (`RULES.md`, `guide/`) holds what has been accepted; this file holds why, and what was turned down.

**This file is the one binding record of decisions** (accepted: P27): the P entries, the team
review's D1–D20 below, their amendments and the fixed defects. The spec of 2026-11-21, the team
review page and the house-style page are views of it; where one differs, this file wins.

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

**Confirmed defects are not proposals** (decided: D20). Code that breaks the guide's own stated
rule, or a kit or template that cannot do what the guide says it does, is fixed at once: a test
that fails on the defect first, then the fix, then a line under "Fixed defects" below. It does
not wait in the queue. A change in what the rule *is* stays a proposal.

Verdicts may also be given on the visual page
(https://claude.ai/artifact/9KxgLNvEkKF6bm1VpbY1q4). This file is the record the skill
reads; the page is optional and is synced on request.

---

## P1 The request filter logs header names, never header values

Status: accepted
Decided: 2026-11-18
Evidence: `core/filters/IWebFilter.java:56-73` (the reference service). Every request was logged at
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
(the reference service).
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
Evidence: the two appointment-service clients in the reference service; pin-service's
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
Note: 2026-12-13, the cleanup fails when a schema it cleans does not exist, no longer when the
query finds no table: a new project's schema has none before its first slice. A misspelt schema
still fails instead of sweeping nothing. With tenancy (P51) it cleans every tenant schema, as the
container's superuser (§11).
Guide section: 11

## P8 Keep a masking annotation (@Sensitive) as a second safety net

Status: rejected
Decided: 2026-11-18
Evidence: a Gson `SensitiveTypeAdapterFactory` in program-management and an older
the reference service.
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
Note: 2026-11-29, Tanvir keeps both lines where a failure is caught in an adapter and the
last-resort handler also logs its own ERROR line (status, code, path): "keep both".
Guide section: 7, 8

## P10 updateByFilter is removed

Status: accepted
Decided: 2026-11-18
Evidence: `BaseRepositoryCustomImpl.updateByFilter` (lines 122-129) via a base controller's
`PATCH /update-by-filter` (the reference service).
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
Note: 2026-12-12, the handler's base-package property is dropped. The one handler covers every
controller, with no package restriction, so routing errors with no handler (404, 405) reach it too
(§8). Only the problem URL is a property: `elioo.web.problem-base-uri`.
Note: 2026-12-13, the interface also has `default int getRetryAfterSeconds()` (0): the one handler
sends `Retry-After` for a code that carries one, such as `TENANT_NOT_READY` (P51; §3, §8).
Guide section: 3, 8

## P13 Liquibase files use formatted SQL headers

Status: accepted
Decided: 2026-11-21
Proposed: 2026-11-18
Evidence: the office changesets are plain SQL files included from `db.changelog-master.yaml`;
Liquibase then derives the changeset id and author from the file path, and nothing records a
rollback.
Today: no author, no explicit id, no rollback in the file.
Change: every changeset file starts with `--liquibase formatted sql`, then
`--changeset elioo:<yyyy-mm-dd>-<slug>`, and ends each change with a `--rollback` line.
Cost: three header lines per file; existing files stay as they are (never edit an applied
file).
Lean: accept. The id and rollback live next to the SQL they describe.
Note: 2026-12-13, the id's date is written yyyy-mm-dd, as every changeset and the `{{date}}`
placeholder have it; this entry first wrote the date without hyphens.
Guide section: 10

## P14 ArchitectureTest bans findById/findAll outside core.base

Status: accepted
Decided: 2026-11-21
Proposed: 2026-11-19
Evidence: the source repos' ArchitectureTest has no rule for it; the reference service's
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

Status: rejected
Decided: 2026-11-21
Reason: superseded by D18: Spring Boot's context propagation and Micrometer Tracing replace HooksConfig and its hand-copied MDC map, so the old mechanism is removed rather than repaired.
Proposed: 2026-11-19
Evidence: the reference service's `core/config/HooksConfig.java:27-46` sets the MDC in `onSubscribe`
only; `onNext`, `onError` and `onComplete` pass straight through.
Today: a `doOnSuccess`/`doOnError` log line that runs on a different thread from the
subscription can print without `traceId`.
Change: set the MDC from the context map in `onNext`, `onError` and `onComplete` too (or move
to Reactor's automatic context propagation with Micrometer's context-propagation library).
Cost: a map copy per signal, or one dependency and a property.
Lean: accept after measuring: missing trace ids on outcome lines defeat the logging rules.
Guide section: 7

## P16 Services that check time take an injected Clock

Status: accepted
Decided: 2026-11-21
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

Status: accepted
Decided: 2026-11-21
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

## P18 Rolling log files have a total size cap

Status: accepted
Decided: 2026-11-21
Proposed: 2026-11-21
Evidence: team review (D13): logs stay in files; logback's rolling policies had `maxHistory`
but no total cap, so a burst of logging could fill the disk and stop the service.
Today: `JsonFile` rolls at 10 MB per hour for 30 days, `ErrorFile` daily for 30 days; no cap.
Change: `<totalSizeCap>${LOG_TOTAL_SIZE_CAP:-1GB}</totalSizeCap>` on both rolling policies.
Cost: none; the oldest archives are deleted first when the cap is reached.
Lean: accept.
Guide section: 7
Note: no log files since P43; nothing left to cap.

## P19 The guide says how to apply the kit in a Spring Boot 3 repo

Status: rejected
Decided: 2026-11-24
Reason: not needed. The kit is for new services (D15), and since the second review SKILL.md does not copy kit code into a Boot 3 repo; a port by hand finds the five differences in the build.
Proposed: 2026-11-21
Evidence: behaviour scenario 1 (2026-11-21), an empty service on Boot 3.4.2: copying the kit's
pieces needed five changes: the Jackson 2 `ObjectMapper` in `SecurityErrorWriter` (Boot 4 has
Jackson 3's `JsonMapper`), `HttpHeaders.keySet()` for `headerNames()` in `IWebFilter`, the Boot 3
packages of `@AutoConfigureWebTestClient` and the Testcontainers imports, a Liquibase 4 cache
reset in the rollback test, and the build (no modular starters).
Today: the kit targets Boot 4 only (D15: new services); an existing Boot 3 repo that takes a kit
piece finds these by trial.
Change: a short table in GUIDE §2, "Using kit pieces in a Boot 3 repo": each difference and its
Boot 3 form. No second kit.
Cost: one table to keep in step with the kit; it goes when the last Boot 3 service moves.
Lean: accept. Existing services stay on Boot 3 (D15), and every one that adopts a kit piece
meets the same five changes.
Guide section: 2

## P20 Routes are denied by default; each role path segment has a role matcher

Status: accepted
Decided: 2026-11-24
Note: the check runs in the service, in the Spring Security filter chain, before any controller; the gateway may check as well. Open endpoints such as registration use the `public` role segment (`/api/v1/<service>/public/<resource>`), which is permitAll.
Proposed: 2026-11-24
Evidence: second review 2026-11-24: `SecurityConfig` only says `.anyExchange().authenticated()`; `Caller.hasRole` is never called; `AUTH_FORBIDDEN` cannot occur; a patient token reaches `/doctor/` and `/admin/` routes.
Today: any authenticated caller reaches every route; the `<role>` path segment is decoration.
Change: deny by default; `pathMatchers("/api/*/*/doctor/**").hasRole("DOCTOR")` per role (from `elioo.security.roles`); a kit test that fails when a controller's role segment has no matcher; a violation fixture where a patient token calls a doctor route.
Cost: one property per service listing its roles; the gateway's checks stay as a second layer.
Lean: accept. Role checks are the one access decision that can be made centrally, and today none is made.
Guide section: 6

## P21 Owned records are read and written only through owner-scoped repository methods

Status: accepted
Decided: 2026-11-24
Note: accepted with the refinement: owned entities implement `OwnedEntity`, and the bare-id methods are banned on their repositories wherever they are called (the persistence adapter is the caller, not the service); tables with no owner keep them.
Proposed: 2026-11-24
Evidence: second review 2026-11-24: `GenericRepositoryCustom.findLiveById(UUID)` and `update(UUID, fields)` take no owner; ArchUnit points developers from `findById` to `findLiveById`, which has the same hole; `DynamicCriteriaBuilder` filters on any mapped column, the owner column included.
Today: "someone else's record is 404" depends on each developer writing an owner-scoped query and its test.
Change: owner-scoped base methods (`findLiveByIdAndOwner`, `updateOwned`); an ArchUnit rule that services and use cases do not call the bare-id methods; an allow-list of filterable fields per endpoint in `DynamicCriteriaBuilder`, the owner filter added by the service only; a violation fixture that reads another owner's record through `findLiveById`.
Cost: a base-layer change every repository fragment follows; it overlaps `SafeRepository<E>`, so it is the first piece of that work.
Lean: accept. It turns the most important rule for health data from a Convention into a check.
Guide section: 9

## P22 `restore(…)` is called only by the persistence adapter, and domain fields are final

Status: accepted
Decided: 2026-11-24
Proposed: 2026-11-24
Evidence: second review 2026-11-24: `{{Feature}}.restore(…)` is public and skips the rule; any service can call it; ArchUnit checks setter names and no-argument constructors, not `final` fields.
Today: a service can build an invalid domain object through `restore`.
Change: ArchUnit: only `..adapter.out.persistence..` (and its mappers) call a domain `restore`; every non-static field of a `..domain..` class is final.
Cost: two rules and two violation fixtures.
Lean: accept. It closes the one public way around "always valid".
Guide section: 5

## P23 `trust-gateway` refuses to start under a staging or production profile

Status: rejected
Decided: 2026-11-24
Reason: not wanted; `trust-gateway` keeps its startup WARN, and which mode production runs in is a deploy decision.
Proposed: 2026-11-24
Evidence: second review 2026-11-24: in `trust-gateway` mode the app only logs a WARN; D4 meant it for demos and PoCs.
Today: a production deploy with `SECURITY_MODE=trust-gateway` trusts a header anyone can send.
Change: startup fails when the mode is `trust-gateway` and the active profiles include `staging` or `prod`.
Cost: one check; a demo on a `prod` profile must change profile.
Lean: accept. It makes D4's "demos only" true by construction.
Guide section: 6

## P24 An allow-list of exception types whose messages may be logged

Status: rejected
Decided: 2026-11-24
Reason: superseded by the D17 amendment of 2026-11-24. "Developers must see everything except PII. No exception can be cut. If that means an error prints PII, then be it, but I can't lose important error info." Stack traces keep their messages; an allow-list is not needed.
Proposed: 2026-11-24
Evidence: second review 2026-11-24: `MessageFreeThrowableConverter` also strips SQL grammar errors, detailed NullPointerException text, Liquibase validation failures and "connection refused host:port"; third-party code that puts a message into the log text itself is not covered either.
Today: every stack trace is message-free (D17), which costs on-call time.
Change: `elioo.logging.exception-messages.allowed`, a list of exception classes whose messages are kept; empty by default, so D17 holds unless a team adds types.
Cost: one property; each type added is a judgement that its message never carries values.
Lean: accept with the empty default; adding a type is the team's call, because D17 was the team's decision.
Guide section: 7

## P25 The guide is split into one file per section, with a one-page rules index

Status: accepted
Decided: 2026-11-24
Proposed: 2026-11-24
Evidence: second review 2026-11-24: GUIDE.md grew from 100 KB to 137 KB (about 34k tokens); a new slice still reads 10 of 15 sections.
Today: one large file, read in ranges.
Change: `guide/00-…md` to `guide/14-…md` plus `RULES.md` (every rule, one line, with its section); SKILL.md reads the index first and only the sections a job needs.
Cost: a mechanical split; the content check follows the files.
Lean: accept. The context cost grows with every round.
Guide section: 0

## P26 Behaviour tests use held-out scenarios, several runs each, graded by a separate agent

Status: accepted
Decided: 2026-11-24
Proposed: 2026-11-24
Evidence: second review 2026-11-24: one run per scenario, graded by the author; scenario 6 failed, SKILL.md changed, the same scenario was rerun until it passed.
Today: a scenario can be passed by tuning the skill to it.
Change: a set of held-out scenarios never used while changing the skill; every scenario run three times; a separate agent grades each run against the written criteria; an access-control scenario (another user's record, a patient token on a doctor route).
Cost: about three times the agent runs per round.
Lean: accept.
Guide section: 11

## P27 `decisions.md` is the one binding record of decisions

Status: accepted
Decided: 2026-11-24
Proposed: 2026-11-24
Evidence: second review 2026-11-24: the decisions live in four places (the decision page, the spec's D-list, decisions.md, GUIDE.md) with two id series.
Today: the spec of 2026-11-21 says it binds; decisions.md holds P entries and a D table.
Change: decisions.md binds; the spec and both pages are views of it, regenerated or marked as snapshots.
Cost: a note on the spec and the pages; no new tooling.
Lean: accept.
Guide section: 14

## P28 Domain errors carry no HTTP status

Status: rejected
Decided: 2026-11-24
Reason: the status is a number on a catalogue entry, not a web type; a second hierarchy costs more than it protects.
Proposed: 2026-11-24
Evidence: second review 2026-11-24: the domain throws `AppException(ErrorCode)`, and `ErrorCode` carries an HTTP status, so the domain knows about HTTP.
Today: one catalogue with statuses; the domain uses it.
Change: a domain error type without a status, mapped to an `ErrorCode` at the edge.
Cost: a second hierarchy and a mapping for every rule.
Lean: reject. The status is a number on a catalogue entry, not a web type; the domain still imports nothing from Spring, and a second hierarchy costs more than it protects.
Guide section: 8

## P29 The clock ban also covers `Clock.system…()` and `new Date()`

Status: accepted
Decided: 2026-11-24
Note: accepted for the ban only; `Ids.newId()` stays on the wall clock.
Proposed: 2026-11-24
Evidence: second review 2026-11-24: `no_clock_free_now` catches no-argument `now()` and `currentTimeMillis()`, not `Clock.systemUTC()` or `new Date()`; `Ids.newId()` reads the wall clock.
Today: two ways round the ban remain.
Change: ban `Clock.systemUTC()`, `Clock.systemDefaultZone()` and `new Date()` outside `ClockConfig`; keep `Ids.newId()` on the wall clock (a UUIDv7 is random anyway; tests assert its version, not its value).
Cost: an extended rule and a fixture.
Lean: accept the ban; reject making ids reproducible.
Guide section: 5

## P30 The token subject logged as `userId` must be an opaque id

Status: accepted
Decided: 2026-11-24
Note: accepted as a Convention only. "Everything has an opaque id; we make sure of it. No hashing." Hashing the subject is not to be proposed again.
Proposed: 2026-11-24
Evidence: second review 2026-11-24: `userId` (every log line, `created_by`) is the token's subject; many issuers put an email or username there; in trust-gateway mode it is the header value; a pseudonymous id is still personal data under GDPR.
Today: nothing checks what the subject looks like.
Change: a Convention that the issuer's subject is an opaque id; optionally, a keyed hash of the subject in logs, if the applicable law or agreements require it.
Cost: issuer configuration; the hash, if chosen, makes support look-ups need the key.
Lean: accept the Convention now; decide the hash with the legal question D17 left open.
Guide section: 7

## P31 `restore(…)` takes the audit columns as one `AuditStamp`

Status: rejected
Decided: 2026-11-24
Reason: "Don't need over-engineering. Audit columns can be there. It is okay." `restore(…)` keeps the five audit parameters; a wide table that hits the parameter cap is reported, never fixed by dropping a column.
Proposed: 2026-11-24
Evidence: behaviour scenario 7 run 2 (2026-11-24): a lab-result domain with "one field per column"
through `restore(…)` hit Checkstyle's 13-parameter cap, and the run dropped two real columns to fit.
Today: `restore` takes the five audit fields (`createdBy`, `createdAt`, `updatedBy`, `updatedAt`,
`deletedAt`) as separate parameters.
Change: a `record AuditStamp(String createdBy, Instant createdAt, String updatedBy, Instant updatedAt,
Instant deletedAt)` in `core/base`; `restore(…)` and the domain take it as one parameter.
Cost: one record and a change to every `restore`; the entity mapper builds the stamp.
Lean: accept. Dropping real columns to fit a parameter limit is the wrong trade.
Guide section: 5, 9

## Team review 2026-11-21

The team of three reviewed the skill (their six issues, a second reviewer's critique, and a meeting
on 2026-11-19) and decided twenty questions on 2026-11-21. The reasoning, options and pros and
cons: https://claude.ai/artifact/H2MLMDaus3WJJjNVrz3Vy9 (a view). The spec
`docs/superpowers/specs/2026-11-21-team-review-decisions.md` is the dated snapshot the rebuild
argued from; this table binds (accepted: P27). Rules carry `(decided: D<n>)`.

| Id | Question | Verdict | Guide |
|---|---|---|---|
| D1 | RFC 9457; does the error response change? | Keep the envelope: an RFC 9457 problem inside `error`; Spring's own errors keep their status | §8 |
| D2 | Instant or LocalDateTime? | Type per job; time from an injected `Clock` (P16) | §5 |
| D3 | Publishing and changing shared libraries | Ten steps and a team policy; override by property, then extension point, then a dated escape hatch. Confirmed 2026-11-29: 90 days of security fixes for the previous major, one library owner approves | §3 |
| D4 | JWT in every service; local runs | `standard` (JWT verified locally) by default, `strict` with a revocation check, `trust-gateway` for demos; record-level checks; mock issuer locally; `aud` names the system (amended 2026-12-03) | §6 |
| D5 | `@Data` on domain classes | By layer: always-valid domain, record DTOs, Lombok entities; ArchUnit and Checkstyle | §5 |
| D6 | Anemic or rich domain | L1 always valid mandatory; L2 where a rule exists; L3 opt-in | §5 |
| D7 | Spring's benefits; where DTOs live | DTOs in `port/in`; no web types in `application` | §5 |
| D8 | `@Transactional` | On application services | §9 |
| D9 | ModelMapper or MapStruct | MapStruct, unmapped targets fail the compile | §9 |
| D10 | Id type | `uuid` with UUIDv7 for new tables | §9, §10 |
| D11 | Audit columns | Spring Data auditing; NOT NULL, no default | §9, §10 |
| D12 | Liquibase style | No `IF NOT EXISTS` (schema excepted); P13; migrate at startup for now | §10 |
| D13 | Log files or stdout | Files plus console, on a mounted volume (P18 caps them). Amended 2026-12-03 by P43: JSON on stdout, no log files | §7, §12 |
| D14 | Dockerfile | The fixed, non-root, layered Dockerfile | §12 |
| D15 | Spring Boot 4 | New services only; the kit runs on 4.1.3 | §2 |
| D16 | Slices sharing domain types | DTOs across slices; ArchUnit stops domain imports | §4, §5 |
| D17 | Personal data in logs | Full mask in our own log lines and in API errors; `userId` on every line. Amended 2026-11-24: stack traces keep their exception messages (P24 note) | §7 |
| D18 | Trace id, HooksConfig | Boot context propagation and Micrometer Tracing; P15 superseded | §7 |
| D19 | The skill in MVC / JPA repos | A stack guard in SKILL.md | SKILL.md |
| D20 | Defects in the proposal queue | Fixed at once, failing test first, logged below | this file |

## Fixed defects

Defects fixed at once under D20, each with the test that failed on it first.

- F1 2026-11-21: the template integration test inserted the owner row without its identity, so
  the owner lookup never matched and the "creates a record" test could never pass. Test: the
  template's `createsRecord`, red in `build-sample.sh` ("null value in column identity").
- F2 2026-11-21: `AbstractIntegrationTest` required the schema to have tables before cleaning,
  so a new project's integration tests were red on day one. Test: `ErrorResponseIntegrationTest`
  on the kit alone; the misspelt-schema direction replayed ("schema mds exists" fails).
- F3 2026-11-21: the functional handler template threw `AppException` synchronously, which skips
  `GlobalExceptionHandler`; Boot answered 500. Tests: `missingTypeIs400`, `malformedIdIs400` in
  functional mode (500 before the fix).
- F4 2026-11-21: Checkstyle's exclusion `.*[\\/]build[\\/].*` dropped every file under any
  directory named `build`, so in such a checkout no rule ran; it now excludes `build/generated/`
  only, and the sample build fails when Checkstyle checks nothing (replayed with the old pattern).
- F5 2026-11-21: the blocking-call rule caught `.block()` only, though badged Enforced; it now
  catches `.block(Duration)`, `blockFirst`, `blockLast`, `blockOptional` and `toFuture().get()`.
  Tests: three violation fixtures, red against the old regex with Checkstyle running.
- F6 2026-11-21: day one was red: `settings.gradle` included `shared:` modules a new project does
  not have (Gradle 9 refuses), the migration test expected tables before any slice, and `core/`
  shipped no tests (coverage 0.28). Test: `build-sample.sh --kit-only`.
- F7 2026-11-21: `PiiMasker.username` showed a 6-character value in full. Test:
  `PiiMaskerTest.defaultMasksEverything` (`"ABC123"` → `****`).
- F8 2026-11-21: a client-sent `trace-id` reached the logs unchecked (a newline could forge a
  line). Tests: `TraceIdsTest.invalidW3cIdIsReplaced`, `TraceIdsTest.clientRequestIdDropsHostileInput`.

- F9 2026-11-24: the kit's integration tests replaced `elioo.security.roles` with
  `{{role}},patient,doctor`, so a slice route under `doctor` passed its tests even when
  `application.properties` did not list `doctor` (found by held-out runs 1 and 3 of H1). The tests
  now keep the service's own roles and add only `kit-a`, `kit-b`. Test:
  `RouteRoleCheckIntegrationTest.testRolesDoNotMaskTheServiceRoles`, red before the rename
  ("not to contain [patient] but found [patient]").
- F10 2026-12-01: the reactive base layer's `liveOnly` returned `criteria.and(live)`, which renders
  `a OR b AND deleted_at IS NULL`, so `selectByCriteria` and `countByCriteria` with an OR chain
  returned soft-deleted rows. Now `live.and(criteria)`. Test: `BaseRepositoryIntegrationTest.orStaysInsideTheLiveFilter`,
  red ("to contain exactly [a] ... but some elements were not expected: [c]").
- F11 2026-12-01: an unmapped sort property reached the SQL, so the reactive base layer answered a
  `BadSqlGrammarException` (500), not `FIELD_INVALID` (400). Every sort property is now resolved
  through the entity mapping first. Test: `BaseRepositoryIntegrationTest.unmappedSortIsRefused`,
  red (BadSqlGrammarException instead of AppException).
- F12 2026-12-01: the reactive `selectByCriteria(criteria, Pageable.unpaged())` called `getOffset()`
  and threw `UnsupportedOperationException` (500); it now reads every live row, sorted if the
  pageable carries a sort. Test: `BaseRepositoryIntegrationTest.unpagedReadsEveryLiveRow`, red.
- F13 2026-12-01: SKILL.md's Kit section named six placeholders to replace, but kit files also
  carry `{{date}}` (the schema changeset's id), `{{role}}` (`elioo.security.roles`) and `{{table}}`
  (a comment in `LiquibaseMigrationTest`), so a new project copied by that list kept them; the
  servlet demo found it. SKILL.md now names `{{date}}` and `{{role}}`, `kit/README.md` explains
  `{{role}}`, and the test's comment names an example table. Test: `check-skill.sh kit`, red
  ("SKILL.md's Kit section does not name the placeholder {{date}}", `{{role}}`, `{{table}}`).
- F14 2026-12-01: a servlet outbound call that got a 4xx or 5xx logged the downstream's whole
  response body: Spring's default status handler builds `RestClientResponseException`'s message as
  "<status> <text>: <body>", the adapter logs the exception and D17 keeps messages, so a body with
  personal or health data reached the logs (P30, P33); reactive's `WebClientResponseException` names
  status, method and URI only. The kit's `RestClient.Builder` now has a default status handler that
  throws `HttpClientErrorException`/`HttpServerErrorException` with that message and keeps the body
  only on the exception. Tests: `HttpClientConfigTest.errorStatusKeepsTheBodyOutOfTheMessage` and the
  adapter template's `errorBodyIsNotLogged`, red ("422 Unprocessable Entity: "{"detail":"body-marker-…"}"").
- F15 2026-12-02: the servlet kit's `ErrorResponseIntegrationTest.filterServerErrorIsLoggedAtError`
  found the handler's line in `build/test-logs/<app>/app-json.log` by path and code only and
  expected exactly one, but the log file outlives a build, so a second plain `./gradlew build`
  (no `clean`) in a new project failed. It now filters by the request's trace id too; the reactive
  twin already asserted "not empty". Test: the same test on a second run without `clean`, red
  ("Expected size: 1 but was: 2").

Review 1's fixes (2026-12-12, commit 11416c6a; `F-<n>` is the review's finding):

- F16 2026-12-12 (F-41): `TenantRecordInterceptor` refused every `platform.*` record (no tenant, or a
  removed one), so analytics' `TenantRemovedListener` never ran and a removed tenant's rows stayed.
  Platform topics now pass unbound. Tests: `TenantRecordInterceptorTest`, `TenantRemovedIntegrationTest`
  (real Kafka, both stacks), `tests/analytics/up.sh --tenancy`.
- F17 2026-12-12 (F-40): `FlagDocument.forService` dropped every `tenant.<slug>.<feature>` override on
  refresh, and `localFlags` read a local override as a feature, so per-tenant overrides did nothing.
  Tests: `FlagDocumentTest`, `FlagsPropertiesTest`, `FeatureGateIntegrationTest.routeFlagOffForOneTenantOnly`
  (both stacks, through the refresher's path).
- F18 2026-12-12 (F-42): the tenancy SQL named `app_<service>` and `migrator_<service>` unquoted, so a
  service named `health-record` could not be provisioned. Test:
  `DatabaseRolesIntegrationTest.hyphenatedServiceProvisions` (both stacks).
- F19 2026-12-12 (F-30): a tenant realm's keys came from the public issuer only, ignoring an internal
  key source; now `elioo.tenancy.internal-issuer-base`, `iss` still checked against the public issuer.
  Tests: `TenantIssuerResolverTest.realmKeysComeFromTheInternalBase`, `internalKeysStillCheckThePublicIssuer`.
- F20 2026-12-12 (F-43): four settings records printed secrets in `toString()` (`CdcSettings`, the
  gateway's `ActivityProperties`, `KeycloakProperties`, `TenancyProperties`). Tests: `CdcSettingsTest`,
  `ActivityPropertiesTest`, `KeycloakPropertiesTest`, `TenancyPropertiesToStringTest`.
- F21 2026-12-12 (F-47): the audit service quarantined a removed tenant's unreadable record after the
  removal. Test: `TenantRemovalIntegrationTest.removedTenantsMalformedRecordIsDroppedNotQuarantined`,
  `quarantineRefusesARemovedTenant`.
- F22 2026-12-12 (F-45): the registry's republish skipped removed tenants, so a rebuilt
  `platform.tenant.v1` forgot them. Test: `TenantApiIntegrationTest.republishIncludesRemovedTenants`.
- F23 2026-12-12 (F-48): the flags server still wrote log files (against P43). Test:
  `AccountsIntegrationTest` reads the stdout `Json` appender.
- F24 2026-12-12 (F-37): `ReportRefreshJob` and `RawLagGauge` lacked `@NotMigrating`, so a migrate run
  started them. Test: `AnalyticsMigrateDeployIntegrationTest` (no such bean in a migrate deploy).
- F25 2026-12-12 (F-73): `AnalyticsRowLevelSecurityIntegrationTest.viewerOfTenantAGetsNoRowOfTenantB`
  searched the whole body for tenant B's day, so it failed on that date (`meta.timestamp`); it reads
  `$.data` now. Test: itself, red on 2026-12-11.
- F26 2026-12-12 (F-74): the Connect metrics rule for Debezium streaming required a `task=` key Postgres
  never registers, so no streaming metric was exported. Proof: Debezium 3.7.1's metric names; no test.
- F27 2026-12-12: test listeners on the wildcard address could take a port another process held on
  127.0.0.1, so requests reached that process (bare 401 or 404) and servlet `--analytics-service
  --tenancy` failed at random. Every test listener binds 127.0.0.1 (§11). Test: the failing mode, red
  with the server pinned to a held port, green twice after.
- F28 2026-12-12: `CachedLookupTest.noTenantContextScopesByTheCallersTenant` (servlet) put three keys in
  a cache of two, and `LogContextIntegrationTest` expected the service version another test context had
  re-configured in Logback: both failed by order. Tests: themselves, red in the `--tenancy` and
  `--tenancy-rls` matrix runs.
- F29 2026-12-12 (F-55, F-60, F-62 to F-65): harness checks passed on input they never checked (two
  empty hashes, a 000 or login redirect, "UP" anywhere in the body, skipped tests, empty `docker
  stats`, a manifest kubectl rejected). Each now fails on it; proven by mutation, no committed test.

Review 2's fixes (2026-12-13; `R3-N-<n>`, `R3-R-<n>` and `AG-…` are the two reviews' finding ids):

- F30 2026-12-13 (AG-N-10): a tenant's Kafka record was applied before the tenant directory had caught up (under rls,
  an unknown tenant's record reached the listener), and admission, realm issuers and tenant connections did not wait
  either. Tests: `TenantDirectoryCatchUpIntegrationTest`, `RlsIsolationIntegrationTest`, `TenantRecordInterceptorTest`
  (both stacks).
- F31 2026-12-13 (AG-N-11): `elioo.migrate`, `elioo.export` and the issuer base went into SpEL raw, so a blank value
  of spaces switched off every `@NotMigrating` bean and a quote failed the start. Tests: `RunModeTest`,
  `TenantIssuersTest.issuerBaseSetIsReadAsAValue`.
- F32 2026-12-13 (AG-N-18): `TenancyStartupCheck` built a property name from the platform database's alias, so
  `shared1` passed for `shared-1` and `Shared_1` failed quoting the value. Test:
  `TenancyStartupCheckTest.platformDatabaseMustBeAnAliasExactly`.
- F33 2026-12-13 (AG-N-1): `tenant_use_cases_are_transactional` refused a `Republisher`'s `topic()` and
  `republishAll()`, which cannot or must not open a transaction. Test: the demos' `TenancyArchitectureTest`
  (appointment, both stacks).
- F34 2026-12-13 (AG-N-28): the servlet relay lock opened its connection with no bound, so a server that accepted TCP
  and never answered held the relay for good. Test: `RelayLockTest` (servlet; the reactive twin pins parity).
- F35 2026-12-13 (AG-N-27): the tenant event schema's `auditRetention` pattern accepted a bare `P`. Test:
  `TenantEventSchemasTest.auditRetentionIsAPeriodOrWithData`.
- F36 2026-12-13 (AG-N-22, AG-N-23): the revocation check and `CallerContextFilter` ran in opposite orders on the two
  stacks: a revoked token with a malformed `X-Subject-Ref` was 400 on servlet, and refusal lines lacked `userId` and
  `tenantId`. Tests: `StrictModeIntegrationTest.revokedTokenIs401WhateverItsHeaders`,
  `revokedRefusalCarriesUserIdAndTenantId`, `SubjectRefIntegrationTest.malformedSubjectRefIs400` (both stacks).
- F37 2026-12-13 (AG-N-12): reactive error answers followed `Accept`, so a client asking for HTML got 406 without the
  real status, `Retry-After` or `Allow`. Tests: `ErrorResponseIntegrationTest.unknownRouteAskedAsHtmlIs404`,
  `wrongMethodAskedAsHtmlIs405WithAllow`, `applicationErrorAskedAsHtmlKeepsRetryAfter` (reactive).
- F38 2026-12-13 (AG-N-19): the reactive `SecurityErrorWriter` threw on a status `HttpStatus` does not name (499).
  Test: `ErrorResponseIntegrationTest.filterStatusErrorWithAnUnnamedStatusKeepsIt`.
- F39 2026-12-13 (AG-N-13, R3-N-10): `DynamicCriteriaBuilder` could not convert a `UUID` or `LocalDate` filter value
  and read any boolean but `true` as `false`. Tests: `DynamicCriteriaBuilderTest.uuidAndLocalDateAreConverted`,
  `otherBooleanValueIsRefused` (both stacks).
- F40 2026-12-13 (AG-N-25): `?size=+500` or non-ASCII digits passed the page-size rule and were clamped to 100. Tests:
  `PageSizeRuleTest.signedOrNonAsciiDigitsAboveTheCapAreFieldInvalid`, `PageSizeIntegrationTest.nonAsciiDigitsAboveTheCapAre400`.
- F41 2026-12-13 (AG-N-14): with `X-Subject-Ref`, the audit columns held the token's subject, not `ref:<value>`. Test:
  `SubjectRefIntegrationTest.subjectRefIsTheAuditor` (both stacks).
- F42 2026-12-13 (AG-N-17): the reactive `RouteRoleCheck` read only the first branch of an or-nested functional route.
  Test: `RouteRoleCheckTest.everyOrBranchIsRead`.
- F43 2026-12-13 (AG-N-21): an idempotency key purged between the claim's insert and its select gave a 500. Test:
  `IdempotencyStoreTest.keyPurgedBetweenInsertAndReadIsClaimedAgain` (both stacks).
- F44 2026-12-13 (R3-N-11): the servlet key expiry caught only `RuntimeException`, so an `Error` ended its schedule.
  Test: `IdempotencyKeyExpiryTest`.
- F45 2026-12-13 (R3-N-8): a tenant's flag override was evaluated in a store of the switched-off features only, all
  on, so an expression read the wrong state of another feature. Test: `FlagEngineTest.TenantOverride`.
- F46 2026-12-13 (R3-N-7): the identifying-columns list missed person-name spellings (`given_name`, `surname`, `*_by`).
  Test: `AnalyticsAllowlistTest.personNameSpellingsAreIdentifying`.
- F47 2026-12-13 (AG-N-26): `AnalyticsAllowlistTest` passed an allowlisted table with no primary key. Test:
  `AnalyticsAllowlistTest.tableWithoutAPrimaryKeyIsRefused`.
- F48 2026-12-13 (R3-N-23): the servlet analytics adapter called `54001`, `58030` and `57000` otherwise than the
  reactive one ("database unavailable" or not). Test: `DatabaseFailuresTest.sqlStateDecides` (both stacks).
- F49 2026-12-13 (R3-N-19): the functional handler answered other codes than the controller (missing or unknown type,
  missing body; one field named for an invalid body). Tests: `{{Feature}}ApiIntegrationTest.missingTypeIs400`,
  `unknownTypeIs400`, `missingBodyIs400`, `invalidBodyNamesEveryField` (`--functional`).
- F50 2026-12-13 (R3-N-21): a value with more than two decimals passed the domain and the API and came back 409. Tests:
  `{{Feature}}Test.refusesMoreDecimalsThanTheColumnKeeps`, `{{Feature}}ApiIntegrationTest.tooManyDecimalsIs400`.
- F51 2026-12-13 (AG-N-34): the analytics `RemoveTenantDataService` passed a failure on without its DEBUG line. Test:
  `RemoveTenantDataServiceTest.portFailurePassesThroughWithItsCode` (both stacks).
- F52 2026-12-13 (AG-N-35): analytics' tenant removal deleted from views too, was refused, and the listener threw.
  Test: `TenantRemovedIntegrationTest.aViewWithATenantColumnIsSkipped` (both stacks).
- F53 2026-12-13 (R3-N-54): the raw copy of `doctor.specialty` was 64 wide for an 80-wide source. Test:
  `AnalyticsSchemaIntegrationTest.rawTypesHoldTheSourceTypes`.
- F54 2026-12-13 (R3-N-55): analytics started with `ANALYTICS_MODE` and `elioo.tenancy.enabled` disagreeing (empty
  reports, or no tenant column). Test: `AnalyticsModeCheckTest` (both stacks).
- F55 2026-12-13 (R3-N-24, AG-N-43): the registry's context-database bootstrap used a fixed password, an unguarded
  `CREATE ROLE` and no `CONNECT` grant. Test: `ContextDbBootstrapIntegrationTest`.
- F56 2026-12-13 (R3-N-25, AG-N-39): the registry's listeners ran on Spring Kafka's default handler (10 quick tries,
  then skip), so a database outage lost a report. Tests: `ProvisioningFlowIntegrationTest.reportOutlastsADatabaseOutage`,
  `poisonReportIsSkippedAfterThreeAttempts`.
- F57 2026-12-13 (AG-N-40): the registry took a command result that named another tenant or kind than its command.
  Tests: `OffboardingFlowIntegrationTest.answerIsBoundToItsCommandsTenantAndKind`,
  `CommandResultStoreIntegrationTest.answersAreBoundToTheirCommand`.
- F58 2026-12-13 (R3-N-26): a lifecycle step whose outcome could not be written stayed `running` until a restart.
  Test: `LifecycleRunnerIntegrationTest.stepWhoseOutcomeWasNotWrittenRunsAgain`.
- F59 2026-12-13 (R3-N-27, AG-N-42): the registry's context-database pools had no socket timeout or keep-alive. Test:
  `ContextDatabasesTest`.
- F60 2026-12-13 (R3-N-28): a migration report counted only if the migrator's clock was not behind the registry's.
  Test: `ProvisioningFlowIntegrationTest.reportFromASlightlySlowClockCounts`.
- F61 2026-12-13 (R3-N-29): a tenant read outside a transaction took a second pooled connection. Test:
  `TenantStoreIntegrationTest.readsTakeOneConnection`.
- F62 2026-12-13 (R3-N-30): a removed host stayed a post-logout redirect and web origin of the tenant's realm. Test:
  `IdentityIntegrationTest.aChangeOfHostsReRunsTheOverlayWithTheNewOrigins`.
- F63 2026-12-13 (AG-N-41): the registry matched a tenant's first admin by username, not e-mail, so one person could
  get two users. Test: `IdentityIntegrationTest` (Order 13).
- F64 2026-12-13 (AG-N-44): the registry's Keycloak client did not sign in again on a 401, kept a trailing `/` of
  `keycloak.url`, and read `overlay.env` otherwise than the overlay. Tests: `KeycloakAdminTest`,
  `RegistryPropertiesTest.keycloakUrlLosesItsTrailingSlash`, `OverlayEnvTest.systemValueReadAsTheOverlayReadsIt`.
- F65 2026-12-13 (AG-N-45): the registry did not check `baseDomain` and `gatewayOrigin`, and read `exportRequired=yes`
  as false. Tests: `RegistryPropertiesTest.baseDomainMustMakeAHostName`, `gatewayOriginMustBeAnOriginWithTheHost`,
  `ConsoleIntegrationTest.createFormShowsViolationsPerField`.
- F66 2026-12-13 (R3-N-32): the gateway did not count a route's response timeout as a breaker failure. Tests:
  `UpstreamFailuresTest.timeoutsAreFoundIncludingTheOnesBehindA504`, `ResilienceIntegrationTest.opensOnTimeoutFailureRateBelowSlowRate`.
- F67 2026-12-13 (R3-N-33, AG-N-47): `GATEWAY_CONNECT_TIMEOUT_MS` and `GATEWAY_RESPONSE_TIMEOUT` changed nothing.
  Test: `UpstreamTimeoutSettingsIntegrationTest`.
- F68 2026-12-13 (R3-N-34): one realm's 4xx opened the gateway's one auth-server breaker for every realm. Tests:
  `RealmTokenCheckTest.oneRealmRefusingTheGatewayDoesNotOpenTheBreakerForTheOthers`,
  `TenantGateIntegrationTest.oneRealmRefusingTheGatewayLeavesTheOtherRealmsWorking`.
- F69 2026-12-13 (AG-N-48): the sign-in's key set and userinfo calls had no bound, and Keycloak down there was 401.
  Tests: `RefreshIntegrationTest.signInCallbackWithUserInfoDownIs503`, `signInCallbackWithKeySetHangingIs503`.
- F70 2026-12-13 (AG-N-49): the gateway's tenancy example matched partner paths without the service segment. Test:
  `ShippedConfigMapTest.tenancyExampleUncommentedBindsAndReachesItsRoutes`.
- F71 2026-12-13 (AG-N-50): baggage `userId` was form-encoded (a space became `+`). Tests:
  `BaggageHeadersFilterTest.theServicesDecoderReadsBackTheExactSubject`, `TraceBoundaryIntegrationTest.aSubjectWithASpaceIsPercentEncoded`.
- F72 2026-12-13 (AG-N-51): a route rate limit or a tenant rate large enough to overflow `int` gave a 500 at the first
  request. Tests: `ShippedConfigMapTest.aRouteRateLimitTooLargeForItsBucketFailsValidation`,
  `TenantRateLimitFilterTest.aRateWhoseDoubleOverflowsKeepsTheLargestBurst`.
- F73 2026-12-13 (AG-N-52): the gateway's `FirebaseApp` was JVM-global under a fixed name and never deleted. Test:
  `FirebaseAppLifecycleTest.twoContextsInOneJvmEachHaveTheirOwnAppDeletedWithIt`.
- F74 2026-12-13 (R3-N-38): the audit runtime user could remove a tenant's streams with no console row, and verify
  called them intact. Tests: `TenantRemovalIntegrationTest.directCallIsRecordedInTheConsoleStream`,
  `GrantsIntegrationTest.tenantRemovalFollowsTheTenancySwitch`.
- F75 2026-12-13 (R3-N-36): the audit retention run did not record itself. Test:
  `RetentionIntegrationTest.retentionRunAsOwnerExitsZero`.
- F76 2026-12-13 (R3-N-37): a refused cross-tenant read in the audit console said it was recorded, and nothing was.
  Test: `TenantConsoleIntegrationTest` (the widen test).
- F77 2026-12-13 (R3-N-39): the audit service's contract fixture was a stale copy of the kit's, and a tenant auditor's
  `VERIFY` row did not name its scope. Tests: `check-skill.sh` (`cmp`), `TenantConsoleIntegrationTest` (the verify test).
- F78 2026-12-13 (R3-N-40): an audit console session outlived the removal of its role while it stayed busy. Test:
  `ConsoleSecurityIntegrationTest.sessionEndsAtItsMaximum`.
- F79 2026-12-13 (R3-N-41): a same-site GET could change flags in the flags console. Tests: `OriginCheckFilterTest`,
  `BrowserGuardsIntegrationTest.sameSiteGetToggleIsRefused`.
- F80 2026-12-13 (R3-N-42): a flags console password change, reset or disable left the account's other sessions signed
  in. Tests: `AccountsIntegrationTest.passwordChangeEndsTheOtherSessions`, `resetAndDisableEndTheSessions`.
- F81 2026-12-13 (R3-N-43): the flags server's changesets named the runtime user unquoted (a hyphenated name failed)
  and granted an unused `DELETE`. Test: `RuntimeUserNameIntegrationTest`.
- F82 2026-12-13 (R3-N-45): Kafka UI served every topic with no login and no network policy. Test: `check-skill.sh
  platform` (`check_platform_kafka`).
- F83 2026-12-13 (R3-N-35): compose files published ports on every interface. Test: `check-skill.sh hygiene`
  (`check_compose_ports`).
- F84 2026-12-13 (R3-N-46): `check-manifests.sh` named the Strimzi schema files in the wrong case for kubeconform.
  Test: `check-skill.sh platform`.
- F85 2026-12-13 (R3-N-48): scripts probed PyYAML without `-I` and then ran `python3 -I`. Test: `check-skill.sh
  platform` (`check_platform_python_probe`).
- F86 2026-12-13 (R3-N-44): an own-database source connector shared the main one's JMX name and signal group. Test:
  `render-test.sh` (`own_db_source_has_own_metrics_and_signal_group`).
- F87 2026-12-13 (R3-N-47): Keycloak conformance checked less than the overlay sets and never the registry console's
  client. Test: `build-keycloak-overlay.sh` (step `conformance-registry-drift`).
- F88 2026-12-13 (R3-N-51): the demos' kit copies had drifted (no P37 or P39 behaviour, among others). Tests:
  `check-skill.sh demo_kit_copies` (`sync-demo-copies.py --check`), the demos' `ErrorResponseIntegrationTest.constrainedParameterIsFieldInvalid`
  and `PageSizeIntegrationTest.size101Is400FieldInvalidNamingSize`.
- F89 2026-12-13 (R3-N-9, AG-N-15): the CI image name kept the owner's upper case, and the demos built and pushed only
  their default service. Test: `sync-demo-copies.py --check` (its `CI` lines).
- F90 2026-12-13 (R3-N-57): the reactive appointment demo's `LiquibaseMigrationTest` asserted no table (its FILL was
  left). Test: itself (`appliesToAnEmptyDatabase`).
- F91 2026-12-13 (R3-R-2): the demos' read adapters turned a passed-through `AppException` into `DATABASE_ERROR`.
  Tests: `DoctorPersistenceAdapterTest.readBySubjectKeepsTheCode`, `PatientPersistenceAdapterTest.readBySubjectKeepsTheCode`,
  `AppointmentViewPersistenceAdapterTest.countsKeepTheCode`.
- F92 2026-12-13 (AG-N-53): every audit console row was untenanted in `console`, so an auditor with no tenant read each
  tenant's search terms, a tenant's auditor never saw who read its data, and the rows outlived `remove-audit`. A console
  row about a tenant is now in `<slug>/console` with `tenant_id` (P51). Rulings: the platform-auditor's read of tenant X
  is X's row and leaves with X (P51, "audit leaves with the tenant"), a read of `-` stays in `console`; a sign-in refused
  as `tenant_mismatch` is the registration's tenant's row (it was that realm's user); the registry's export row
  (`system:tenant-registry`) stays in `console`, the platform's record of a hand-over, as `TENANT_STREAMS_REMOVED` does;
  an action about a removed tenant is refused (403, or a failed sign-in `tenant_removed`), nothing of the tenant is
  written, and one `ACCESS_REFUSED` (or `SIGN_IN_REFUSED`) row goes to `console` holding only the tenant, the action and
  the reason. Rows written before stay in `console`. After review (2026-12-13): the platform-auditor's verify of
  an entity picks a tenant, as a search does, and is that tenant's row with the entity; the export run mode reads
  every tenant, so its row stays in `console` with the subject, entity or actor it exported, the only record of what
  left (read by the platform realm's auditors only); the platform-auditor's pick must be a tenant the service has
  seen (a stream, an activity record or a removal marker; it holds no list of tenants), else 400 with no row, so a
  typo starts no `<slug>/console`; a console write waits at most 5 s for a lock (`ConsoleAuditor.LOCK_WAIT`, a
  constant as retention's 10 s is), so a request about a tenant being removed answers 503 instead of holding a pool
  connection for the whole delete; the ingest still waits. Tests:
  `TenantConsoleIntegrationTest.consoleRowsAboutATenantAreThatTenants`, `signInRefusalAndVerifyFollowTheUsersTenant`, `platformAuditorsEntityVerifyIsThePickedTenants`,
  `platformAuditorsUnknownTenantIsRefused`, `concurrentConsoleWritesKeepOneChain`,
  `TenantRemovalIntegrationTest.tenantConsoleStreamLeavesWithTheTenant`, `consoleActionAboutARemovedTenantIsRefused`,
  `mismatchedSignInOnARemovedTenantsRealmIsRefused`, `removedTenantsUserIsRefusedAPlatformPage`,
  `removedTenantsUserWithoutTheAuditorRoleIsRefused`, `consoleWaitOnATenantsLockIsBounded`,
  `TenantExportIntegrationTest.tenantsConsoleStreamIsExported`, `ConsoleAuditorTest.removedTenantIsRefusedAndRecordedInConsole`,
  `ConsoleScopeTest.platformAuditorsPickMustBeKnown`.
- F93 2026-12-13 (AG-N-55): the audit service bound `elioo.activity.retention` as a `Duration` (`6m` was six minutes,
  `180` 180 ms) and neither retention had a floor (`AUDIT_RETENTION=7` was 7 days), so one retention run could drop
  every past month. Both are periods now, and the start is refused, naming the property, below a year (audit) or
  31 days (activity). Ruling: a period's shortest length is counted, a year as 365 days and a month as 28, so `1m` is
  under the 31-day floor and `12m` meets the year. After review (2026-12-13), a ceiling too: 100 years for the audit
  retention (every digest is object-locked for it in compliance mode, which nobody can shorten, so `700y` is refused)
  and 2 years for the activity one (an investigation's trail of user ids and addresses; a longer need is the audit
  trail's), counted at a period's longest (a year 366 days, a month 31) against years of 366 days, so `100y` and
  `1200m` meet it. An `ACTIVITY_RETENTION` written as a duration (`4320h`) now refuses the start: GO-LIVE says to
  write `180d`. The Deployment and the retention CronJob read both from one ConfigMap key each. Tests:
  `RetentionPropertiesTest`, `RetentionIntegrationTest.subFloorRetentionNeverReachesTheDrop`,
  `check-skill.sh platform` (`check_platform_audit`).
- F94 2026-12-13 (AG-N-60): the audit GO-LIVE said the retention CronJob holds the digest destination and key, and the
  Dockerfile named `--elioo.audit.export=<file>` (the file is `--elioo.audit.out`). Docs only; no test.
- F95 2026-12-13 (AG-N-64): F81 quoted `${runtimeUser}` by editing two flags-server changesets that were already
  applied (`create-schema.sql`, `grant-runtime-user.sql`), so a database migrated before F81 failed Liquibase's checksum
  validation and the server did not start. Both now carry `--validCheckSum: ANY`, with a comment. Ruling: `ANY`, not
  the earlier checksum: Liquibase fills a changelog parameter in before it computes a formatted-SQL checksum (read in
  Liquibase 5.0.4's parser and checked with its own code), so the earlier checksum differs per runtime user and no one
  value could be listed; for a name that applied unquoted, the quoted grant is the same grant. The same range widened
  the demo analytics services' `raw.appointment_doctor.specialty` from 64 to 80 by editing its applied create
  changeset: the demos' copies carry its earlier checksum (`9:1134fc19a51701dee2c02fa21c57375c`, computed by Liquibase
  5.0.4; the text holds no parameter), and a new changeset, `widen-raw-appointment-doctor-specialty.sql`, widens a
  database that applied the 64 (on one made at 80 it changes nothing). The analytics template has the new changeset
  too, so a rendered service and the demos stay alike (on a service rendered since, it changes nothing), and
  `check-skill.sh` compares a demo changeset with the template without its versioned `--validCheckSum` lines (a demo's
  `ANY` would still differ). The demos' copy of the new changeset is dated `2026-11-21`, the date the check renders
  the template with, not the day it was written: an id only has to be unique, so neither copy is to be "fixed". GUIDE
  §10 says how an applied file that was edited anyway stays valid. Tests: `ChangelogUpgradeIntegrationTest` (the
  changelog from before F81, then today's, on one database), the demos' `AnalyticsChangelogUpgradeIntegrationTest`
  (the changelog from before the widening, whose stored checksum must be the listed one, then today's, which validates
  and widens the column), the demos' `AnalyticsSchemaIntegrationTest` (applies, types, every changeset rolls back),
  `check-skill.sh platform` (`check_demo_analytics_drift`). Both edits came in f6736485 (#8). A sweep of every
  changelog file modified in place since c4a6fbd8 (#6) found one more of the same class: F18 (11416c6a, #7) quoted
  `"app_{{service}}"` by editing the tenancy kit's two applied platform changesets (`create-outbox-event-table.sql`,
  `create-idempotency-key-table.sql`) and every demo copy. They now carry `ANY`, with a comment: the kit renders the
  date and the service's name into their text, so the earlier checksum differs per service (the demos' three
  services have three each, computed by Liquibase 5.0.4) and a kit file cannot list one; for a login that applied
  unquoted the policy and grant are the same. Test: the tenancy layer's `PlatformChangelogUpgradeIntegrationTest`
  (the c4a6fbd8 platform changelog, `platform-before-f18/`, then today's shared migration on one database: the two
  keep their first rows and are not run again). Every other modified changelog file in the range is a master or
  include list that only gained includes or comments, a template (new renders only), or a bootstrap script that is
  not a changeset.
- F96 2026-12-13 (AG-N-63): every service's refresher read the whole property store (`GET
  /ff4j/propertyStore/properties`: every service's switches and every tenant's overrides) and filtered it in the
  service, so the answer grew with tenants × overrides until it passed the 1 MB cap; then the refresh failed for good,
  the group with it, and only one WARN said so. The flags server now takes `?service=<name>` and answers only that
  service's switches and the tenant overrides of its group's features, in one query (`ServiceProperties`); without
  `service` (or with a blank one) it answers as before. Its group read runs in one read-only transaction, so ff4j's 1
  + 3 per feature queries share one connection. The kit (both stacks) asks with `?service=<spring.application.name>`
  and still filters (`FlagDocument.forService`). Ruling, read from the refreshers: the properties call came first and
  its failure ended the fetch before the group was asked; now a failed properties call does not stop the group, and
  the features the group switched off apply with the last good properties (`FlagSnapshotUpdater.switchOffsOnly`),
  still reported as a failure. Only switch-offs (review of this fix): a feature switched on, added or removed may come
  with tenant overrides that narrow it, and those are in the properties that failed, so applying it could widen a
  feature for a tenant; a kill switch is what must not wait. Limits: before any properties have loaded nothing loads;
  a group 404 after a failed properties call is a failure, not "no feature left" (a wrong base URL answers 404 to
  both); when the group fails too, or answers what does not parse, the properties' failure is the one reported. A
  timeout is `TIMEOUT` whichever fired (the call's deadline, Reactor Netty's response timeout, a socket's), so the
  meter's `error` tag is stable; the reactive pool's pending wait is a call deadline, not the connect timeout, so the
  group's call outwaits the close of a properties call cut off at its deadline. New meters (`FlagRefreshMetrics`, only
  when enabled and a `MeterRegistry` is there): `elioo.flags.refresh.failures{error}` and `elioo.flags.refresh.age`,
  the seconds since the last whole refresh. The kit ships no Prometheus rules for flags, so GUIDE §15 names the alerts
  instead. Tests: `ReadContractIntegrationTest` (`?service=` answers exactly the share `forService` keeps of the whole
  answer, for meds and for another service; no or a blank `service`, every property), the stacks' `*FlagRefresherTest`
  (the request carries the service; a failed properties call counts, warns once, keeps the properties, lands a
  switch-off and never a switch-on; the switch-off lands after a properties timeout and after a 1 MB answer; group 404
  and an unreadable group after it; the client's response timeout is `TIMEOUT`; first load), `*FlagRegistrationTest`
  (the call order with the query), `FlagRefreshMetricsTest`, `tests/flags-server/up.sh` (`?service=` on the running
  server).
- F97 2026-12-14 (AG-N-67): in a tenant realm the overlay gave the audit console's client only
  `<base>/login/oauth2/code/keycloak`, but the console signs a tenant's auditors in through its registration
  `tenant-<slug>`, so Keycloak refused every auditor of every realm-mode tenant (the audit GO-LIVE's manual step was
  never run for a tenant the registry made later). With `TENANCY=tenant-realm` the overlay now registers
  `<AUDIT_CONSOLE_BASE_URL>/login/oauth2/code/tenant-<TENANT_ID>` (both copies, `platform/keycloak/` and
  `tenant-registry/overlay/`), so the registry's identity step sets it in every realm it makes, and `conformance.sh`'s
  `audit-client` wants it in a tenant realm. Rulings: in a tenant realm the client gets the tenant URI only, as the
  gateway client does (the platform registration `keycloak` never targets a tenant realm); merge only adds, so a realm
  made before keeps its `.../keycloak` URI and is repaired by one overlay run on it, which `conformance.sh
  --each-tenant-realm` points to (`FAIL audit-client`); the manual step is gone from the audit GO-LIVE. Tests:
  `build-keycloak-overlay.sh` (step `tenant-realm-audit-redirect`: the URI on a new realm, the old realm fails
  `audit-client`, a re-run adds it and passes), `IdentityIntegrationTest.auditConsoleClientHasTheTenantRedirect`.
- F98 2026-12-14 (AG-N-68): the analytics GO-LIVE erased a removed tenant's Kafka records "at once" by stopping the
  sink and deleting records to the end offset. The `cdc.<context>.<table>` topics hold every tenant's records (the
  router merges the tenant schemas, and own-database sources write the same topics), so that deleted the other
  tenants' unwritten changes too, and the sink resumed after them with no error: `raw` drifted silently. Docs only,
  within P52: the runbook says the topics are shared and cannot be erased per tenant; the default is the §19 7-day
  tail, after the tenant's writes stop and the sink is drained past them before `removed`. Erasure at once, when
  required, stops every source of the service, waits for sink lag 0, deletes only up to the sink group's committed
  offsets (`kafka-consumer-groups.sh --describe` into `kafka-delete-records.sh --offset-json-file`), then resumes the
  sink and the sources; it removes every tenant's already-written records, which `raw` keeps. GUIDE §19 says the same.
  No test (a runbook; the offsets file's `awk` was checked against a sample `--describe` output).
- F99 2026-12-14 (AG-N-70): `render-connector.sh --database <alias>` used `CDC_DB_HOST` and `CDC_DB_NAME`, which
  default to the main database, so a tenant's own-database source rendered with the main environment streamed the
  main database a second time and never the alias's, with nothing failing. It now exits 2 unless both are set for an
  alias other than `main`. Ruling: they are not derived from the alias, because an alias's database is whatever its
  `elioo.tenancy.databases.<alias>.jdbc-url` says. The default `database.dbname` is `db_id(service)` (`health-record`
  is `health_record`, as its login, slot and publication are named); the service (`[a-z][a-z0-9-]{0,58}`, not
  `platform` or `tenant`), the context (`[a-z][a-z0-9_]{0,24}`) and the alias (`[a-z][a-z0-9-]{0,30}`) follow the
  registry's rules, so nothing else reaches the heartbeat SQL, a slot name or `metadata.name`. The variables are in the
  analytics README ("Rendering the connectors"); `check-skill.sh` renders the demos' own-database source with
  `CDC_DB_NAME=appointment` (the committed files are unchanged). Test: `tests/render-test.sh`
  (`dbname_defaults_to_the_underscore_form`, `own_db_needs_host_and_name`, `own_db_needs_name`, the `refuses_*` cases;
  the own-database golden now has its own host).
- F100 2026-12-14 (AG-R-7): the analytics GO-LIVE named the Debezium streaming metrics in mixed case
  (`..._MilliSecondsBehindSource`), but `connect-metrics.yaml` sets `lowercaseOutputName`, so no such series exists and
  an alert on it never fires. The GO-LIVE names them in lower case, and the rule says so in a comment. Docs only; no
  test.

## Amendments

- D4, 2026-12-03 (auth design §5.2): a token's `aud` names the system, not the service — one user token is forwarded between the system's services, and the audience check still refuses another system's tokens; roles are read from `elioo.security.roles-claim`, a claim name or a dotted path, and match regardless of case (token and trust-gateway header).
- D17, 2026-11-24 (Tanvir, on P24): "Developers must see everything except PII. No exception can
  be cut. If that means an error prints PII, then be it, but I can't lose important error info."
  Stack traces in every appender keep their exception messages; `MessageFreeThrowableConverter`
  is removed. Unchanged: the code's own log lines carry ids, never values (`PiiMasker` where a
  value must appear); a constraint violation is still logged by constraint name and ids (P17),
  which shows everything but the value; API errors still carry no exception message.

## P32 Values that classify a patient's health are not logged, enums included

Status: accepted
Decided: 2026-11-29
Proposed: 2026-11-24
Evidence: held-out scenario H1 (2026-11-24), runs 1 and 2 logged an allergy's `category` and
`severity` at INFO and WARN beside `patientId` ("patient X has a SEVERE DRUG allergy"); the
separate graders failed them on "no clinical value in a log line". The agents copied the
template, whose service logs `type={}` (the vital sign's type) at INFO with the patient id.
Today: §7 bans "clinical values and free text" but does not say whether an enum that classifies
a patient's health (severity, category, diagnosis type) is one; the template suggests it is not.
Change: §7 says any field of a health record other than its ids is a value, enums included; the
templates log ids and error codes only (the `type=` goes from the service's log lines).
Cost: less context in INFO lines; support finds the type through the id.
Lean: accept. "Patient X has a severe drug allergy" next to an id is health data about a person,
whether the field is free text or an enum.
Guide section: 7

## P33 No health data or personal data in a URL

Status: accepted
Decided: 2026-11-29
Proposed: 2026-11-29
Evidence: D17 as amended on 2026-11-24 keeps exception messages, and Reactor's checkpoint note in
a stack trace names the full request URI with its query (`ErrorResponseIntegrationTest`); access
logs and browser history keep URLs too.
Today: nothing said where a value may travel; `?mobile=…` reached the error log.
Change: a §6 Convention: paths and query strings carry ids only, never health data or personal
data; values go in the body. Tanvir's words: "never health data is in url".
Cost: a search by a personal value (a phone number) is a POST with a body.
Lean: accept.
Note: 2026-12-12, a filter that picks a kind of record (an enum such as `type`) may be a query
parameter; values about the person (readings, names, diagnoses, severity) may not.
Guide section: 6

## P34 Reactive kit on Java 25

Status: accepted
Decided: 2026-12-01
Proposed: 2026-12-01
Evidence: spec `docs/superpowers/specs/2026-12-01-servlet-stack-design.md` §4.3 and §4.4. The
reactive kit was on Java 21 by carry-over; D15 decided Spring Boot 4, not Java.
Today: kit toolchain, Dockerfile and CI use Java 21.
Change: the kit's root build, Dockerfile and CI workflow use Java 25 (the current LTS); the
harness and the demo move with it. Code and rules do not change.
Cost: one JDK 25 on developer machines and CI.
Lean: accept. One toolchain, one base image and one CI setup for both stacks, a longer support
window, and opt-in compact object headers (JEP 519).
Guide section: 2, 12

## P35 A second stack: servlet

Status: accepted
Decided: 2026-12-01
Proposed: 2026-12-01
Evidence: spec `docs/superpowers/specs/2026-12-01-servlet-stack-design.md`; measurements in
`docs/evidence/2026-11-30-reactive-vs-virtual-threads/README.md`.
Today: the skill has one stack, reactive (WebFlux, R2DBC).
Change: the skill holds a second stack, Spring MVC on virtual threads, in the same guide, with
`kit/` and `templates/` split by stack (spec §4):
- one skill with a shared guide and stack-specific parts side by side (§4.1);
- data access with Spring Data JDBC for repositories and `JdbcClient` for SQL the criteria API
  cannot express (§4.2);
- Java 25 for the servlet stack, so a virtual thread is not pinned inside `synchronized`
  (JEP 491) (§4.3);
- the servlet stack proven by the harness plus an appointment demo rebuilt as `demo-servlet/`
  (§4.5);
- Tomcat as the server, and `RestClient` on Reactor Netty (`ReactorClientHttpRequestFactory`)
  with the connection pool and timeouts set by properties (§4.6).
Cost: more to maintain: each shared rule is checked against two stacks.
Lean: accept. A shared guide keeps shared rules in one place; the evidence shows both stacks are
viable.
Guide section: 0, 2, 5, 6, 7, 8, 9, 11, 12, 13

## P36 Pool rule for the reactive stack

Status: accepted
Decided: 2026-12-04
Proposed: 2026-12-01
Evidence: spec `docs/superpowers/specs/2026-12-01-servlet-stack-design.md` §5.4a and §5.11;
`docs/evidence/2026-11-30-reactive-vs-virtual-threads/README.md` (pool size moved throughput more
than the stack: default `WebClient` pool vs raised, 4.9k to 9.2k rps).
Today: the R2DBC pool (r2dbc-pool) and the `WebClient` connection pool run on library defaults.
Change: the pool rule of §5.4a applied to the reactive stack: the R2DBC pool and the `WebClient`
pool are each set in `application.properties` from an environment variable with a stated default;
a kit startup check refuses to start when one is not set explicitly; one violation fixture per
pool. Nothing in the reactive kit changes until accepted.
Cost: a startup check, two fixtures and a few properties per service.
Lean: accept.
Guide section: 9

## P37 A constrained handler parameter answers FIELD_INVALID on both stacks

Status: accepted
Decided: 2026-12-04
Proposed: 2026-12-01
Evidence: the two handlers: `kit/reactive/…/core/adapter/in/web/GlobalExceptionHandler.java` and
`kit/servlet/…/core/adapter/in/web/GlobalExceptionHandler.java` both let Spring's
`HandlerMethodValidationException` (a `ResponseStatusException`) fall to their status path, while a
`@Valid` body and a `ConstraintViolationException` answer `FIELD_INVALID` with the field names.
Today: a constrained handler parameter (`@RequestParam @Min(1) int count`) answers 400 `HTTP_400`
on both stacks, with no field named.
Change: a `HandlerMethodValidationException` handler on both stacks answering 400 `FIELD_INVALID`
with the field (parameter) names, never their values; a test on each stack.
Cost: a code change visible to clients (the code of that 400 changes from `HTTP_400`).
Lean: accept.
Guide section: 8

## P38 Connection/transaction-acquire failures answer DATABASE_ERROR on both stacks

Status: accepted
Decided: 2026-12-04
Proposed: 2026-12-01
Evidence: `kit/servlet/…/core/adapter/in/web/GlobalExceptionHandler.java:118-125` and
`kit/reactive/…/core/adapter/in/web/GlobalExceptionHandler.java:108-110` answer any exception no
adapter wrapped as 500 `INTERNAL_ERROR`; `kit/servlet/…/GlobalExceptionHandlerTest.java:153-172`
pins an unwrapped `CannotGetJdbcConnectionException` to `INTERNAL_ERROR`;
`templates/servlet/main/application/service/{{Feature}}Service.java:50` opens the transaction
(`@Transactional`) before any adapter runs, so a pool timeout there is a
`CannotCreateTransactionException` that no adapter wraps; while
`kit/servlet/src/main/resources/application.properties:23-24` says a pool timeout "fails as
DATABASE_ERROR".
Today: a pool timeout inside an adapter answers `DATABASE_ERROR`; the same timeout when a
`@Transactional` method starts, or in a read no adapter wraps, answers `INTERNAL_ERROR`. The two
stacks agree with each other, but not with the kit's own comment or with what the failure is.
Change: both kits' handlers answer 500 `DATABASE_ERROR` for a failure to get a connection or start
a transaction (servlet: `CannotGetJdbcConnectionException`, `CannotCreateTransactionException`;
reactive: `CannotCreateTransactionException` and the R2DBC pool's acquire timeout), logged once at
ERROR with the exception; the servlet test above flips, and one test per stack proves the
`@Transactional` path.
Cost: a code visible to clients changes for these failures (`INTERNAL_ERROR` to `DATABASE_ERROR`);
one more branch in each handler.
Lean: accept. The code names the failure (the database was not reachable in time), whichever layer
saw it first.
Guide section: 8, 9

## P39 A page-size cap in the kit

Status: accepted
Decided: 2026-12-04
Proposed: 2026-12-01
Evidence: `templates/servlet/main/adapter/in/controller/{{Feature}}Controller.java:91` takes a
`Pageable` with `@PageableDefault(size = 20, …)` and no cap, so Spring Data's resolver clamps any
`size` silently at its own 2000; `kit/servlet/src/main/resources/application.properties` sets no
`spring.data.web.pageable.*`; the reactive demo caps at 100 and answers 400 above it
(`demo/services/appointment/src/main/java/com/elioo/appointment/appointment/adapter/in/controller/DoctorAppointmentController.java:61`,
`@Max(100)`), as does `demo-servlet` (`…/DoctorAppointmentController.java:63`).
Today: a servlet slice built from the template reads up to 2000 rows per page on request; the cap
is a library default, which the pool rule's reasoning (§9) rejects for pools.
Change: the servlet kit's `application.properties` sets `spring.data.web.pageable.max-page-size`
(100) with a comment giving its reason (one request's rows, memory and database time stay bounded);
the reactive kit gets the equivalent, a `ReactivePageableHandlerMethodArgumentResolver` with
`setMaxPageSize(100)` (Boot's `spring.data.web.pageable.*` binds on servlet only), for an endpoint
that takes a `Pageable`; a test per stack. The property clamps (a `size` of 500 answers 100 rows);
whether a `size` above the cap should answer 400, as the demos do, is part of this decision.
Decided 2026-12-04: a `size` above the cap answers 400 `FIELD_INVALID` naming `size` (as the demos
do), not a silent clamp; the kit's resolver setting stays as the second net.
Cost: a client that asks for more than 100 rows gets 400 `FIELD_INVALID` naming `size`, and pages
through the rest 100 at a time.
Lean: accept.
Guide section: 6, 9

## P40 A pattern for a role that reads across owners

Status: accepted
Decided: 2026-12-04
Proposed: 2026-12-01
Evidence: `tests/behaviour/results-2026-12-01.md:90-92` (held-out H4, now tuning scenario 11: a
pharmacist's pending-refill queue spans every patient; two of three runs wrote named cross-owner
queries, one recorded a proposal in its own copy); `tests/behaviour/scenarios.md:151-152` (11b: the
pharmacist's list is a separate, role-scoped read); `kit/servlet/…/core/base/OwnedRepositoryCustom.java:15-33`
and `kit/reactive/…/core/base/OwnedRepositoryCustom.java:16-34`: every read takes an `ownerId`.
Today: an `OwnedRepository` has no read without an owner, and §9 says nothing about a role that
legitimately reads every owner's rows (a pharmacist, a doctor's queue, an admin view). Runs filter
`deleted_at IS NULL` by hand in a named query, and the sort allow-list is not applied there.
Change: a base-layer read on `OwnedRepositoryCustom`, on both stacks (e.g.
`selectAcrossOwnersByCriteria(Criteria, Pageable)` and its count), that still applies the live
filter and resolves every sort property through the entity mapping (`FIELD_INVALID` otherwise);
§9 shows it with the queue example: called only from a use case behind a non-owner role's route,
in its own port method whose name says it reads across owners, with a test that the owner's route
cannot reach it.
Cost: the base layer gains an unscoped read; on an owner's route it would leak other owners' rows,
so the route's role and its test are the guard.
Lean: accept, with a base-layer method that still applies the live filter and the sort allow-list.
Guide section: 9

## P41 Feature flags for every API (client side)

Status: accepted
Decided: 2026-12-02
Proposed: 2026-12-02
Evidence: `docs/superpowers/specs/2026-12-02-feature-flags-client-design.md` (approved 2026-12-02);
no kit file reads a flag today, so an unfinished or misbehaving API changes only by a deploy.
Today: hiding an unfinished API, switching one off during an incident, or choosing between two
implementations at runtime each need a code change and a deploy.
Change: every service reads its flags from a central ff4j server through an in-memory ff4j
snapshot, refreshed in the background and evaluated through OpenFeature; a route gate after the
security chain answers an `@Unreleased` route off with the no-route 404 `HTTP_404`, and a released
route switched off with 503 `FEATURE_DISABLED`; a route with no flag answers normally. This first
step adds the catalog entries (`ff4j` 3.0.0, `openfeature` 1.23.0), `@Unreleased`,
`ErrorCode.FEATURE_DISABLED` and the ArchUnit rule `domain_and_application_are_free_of_flags` on
both stacks; the gate, refresher and switches follow in the same plan.
Cost: two more libraries per service; a flag outage cannot take an API down, because every read is
in memory and the default is on.
Lean: accept.
Guide section: 2, 4, 5, 8, 15
Spec: `docs/superpowers/specs/2026-12-02-feature-flags-client-design.md`

## P42 The gateway starts every trace; userId travels as baggage

Status: accepted
Decided: 2026-12-03
Proposed: 2026-12-03
Evidence: §7 today: `traceId` (W3C, Micrometer Tracing) and `Trace-Id` (`IWebFilter`) are two
different values, so a client's `Trace-Id` does not open the trace; `userId` comes from the token
each service receives, so after the first service-to-service hop the user is lost from the logs; a
client outside can send `traceparent` and `baggage` and join or pollute traces.
Today: each service starts or continues a trace on its own; `userId` reaches only the first
service's log lines.
Change: built with the gateway. The gateway is the trust boundary: it drops incoming
`traceparent`, `tracestate` and `baggage` from outside and starts a fresh trace (a client's own id
is kept as `client-request-id`); it sets `trace-id` to the W3C `traceId`, so `Trace-Id` and
`traceId` are one value everywhere; after introspection it puts `userId=<sub>` in W3C baggage and
is the only one that sets it; sampling is decided at the gateway and services follow the parent.
In every service `userId` is a baggage remote and correlation field, so it reaches the MDC and
every outbound call; it is for logging only, never authorization: the token stays the truth, and
a mismatch logs a WARN. One exception, decided 2026-12-05 (option b): a trusted internal service's
own token, a client-credentials token whose realm roles hold the service role
(`elioo.security.service-role`, default `internal-service`, read from the verified token only),
keeps the `userId` its caller sent in baggage, with no WARN, so a user's id survives a hop through
a service that calls another on the user's behalf; a user token still wins, and a `userId` claimed
with no token (a public route) is dropped. Tests: the gateway drops outside headers and forwards its own; an outbound
call carries `traceparent` and the baggage; log lines on other threads carry the same `traceId`
and `userId`.
Cost: one baggage field per service and a kit test; traces never join a client's own trace.
Lean: accept.
Guide section: 7
Note: the services' half is built (kit and demos, 2026-12-04, plan docs/superpowers/plans/2026-12-04-telemetry-kit.md); the gateway's half is built with the gateway (P49). The service-token rule (2026-12-05) is built in the kit and the demos' copies with the gateway build (Task 5A); the Keycloak team creates the realm role and gives it to the service accounts that call other services (platform/keycloak/GO-LIVE.md).

## P43 OpenTelemetry (OTLP) to a Collector instead of Zipkin

Status: accepted
Decided: 2026-12-03
Proposed: 2026-12-03
Evidence: today traces go from every service straight to Zipkin (`spring-boot-starter-zipkin`),
logs to a file volume, and metrics are not exported; changing a backend means changing every
service; head sampling loses most errors; personal data cannot be dropped in one place.
Today: Micrometer Tracing on Brave, Zipkin reporter per service; JSON logs to a file volume.
Change: built with the gateway. Services keep Micrometer as their API; the bridge underneath
becomes OpenTelemetry: traces and metrics are pushed over OTLP to an OpenTelemetry Collector by a
batching, asynchronous exporter that never blocks a request; logs are JSON on stdout, read by the
Collector on the node. Propagation stays W3C, so services can move one at a time. The Collector
(not the services) adds Kubernetes attributes, redacts sensitive attributes, tail-samples (every
error and slow trace, a share of the rest) and exports to whatever backends run (Zipkin, Graylog
and Prometheus at first). Locally `--up` runs a Collector and one all-in-one development image.
Scope: this skill owns what services emit, up to the Collector; the Collector per environment and
the backends (several stacks to choose from) belong to a separate observability skill. The
contract between them: OTLP to `OTEL_EXPORTER_OTLP_ENDPOINT`; `service.name`, `service.version`,
`deployment.environment` on every signal; JSON logs on stdout, one object per line, with
`traceId`, `spanId`, `userId`, `Trace-Id`, level, logger, message; W3C `traceparent` and `userId`
baggage (P42); Micrometer's standard metric names with latency histograms; no personal or health
data in span attributes or metric tags (P32, P33), redaction in the Collector being a second net.
Cost: one more component to run (the Collector) and its config under review; OTel's Java logging
and Boot integration are newer than Brave and Zipkin, so versions are pinned and tests prove
behaviour, not config.
Lean: accept.
Guide section: 2, 7, 12
Note: the services' half is built (kit and demos, 2026-12-04, plan docs/superpowers/plans/2026-12-04-telemetry-kit.md); the gateway's half is built with the gateway (P49).
The Collector per environment and the backends stay with the observability skill.

## P44 Idempotency-Key for endpoints a client may send twice

Status: accepted
Decided: 2026-12-04
Proposed: 2026-12-03
Evidence: gateway discussion 2026-12-03: a mobile client that loses the network after the server
saved a booking or payment retries and creates a duplicate; the gateway cannot prevent it, because
only the service knows whether the write committed.
Today: no kit support; a retried POST creates a second record.
Change: as the spec. A marked endpoint takes the kit's `IdempotencyKey`, resolved from the
`Idempotency-Key` header (missing: 400 `FIELD_REQUIRED`; another form: 400 `FIELD_INVALID`); the
template's create is marked. The use case calls the kit's `claim(key)` explicitly, first inside its
own transaction, and `complete(key, resultType, resultId, statusCode)` last, so the claim commits
or rolls back with the business write; no filter or aspect. The kit stores the key, the caller's
subject, a fingerprint of the request and the result's id, type and status, never the response. A
retry with the same key and request re-reads the resource by that id as it is now and answers the
stored status; the same key with another request answers 422 `IDEMPOTENCY_KEY_REUSED`; a retry
while the first still runs waits up to 5 s, then 409 `IDEMPOTENCY_IN_PROGRESS`; keys expire after
24 hours (`elioo.idempotency.ttl`). The gateway only passes the header through, checked for length
and characters, and never retries a non-idempotent method. The spec's `elioo.idempotency.enabled`
switch is dropped (ruling R13): the changeset and the expiry job ship in every service, because
every slice's create is marked by default.
Cost: one table, its expiry job and two explicit calls in each marked use case, per service.
Lean: accept.
Guide section: 6, 9
Spec: `docs/superpowers/specs/2026-12-04-idempotency-design.md`

## P45 Caching and read models for data many services need

Status: accepted
Decided: 2026-12-04
Proposed: 2026-12-03
Evidence: discussion 2026-12-03: user profile data is read by every service on most requests and
changes rarely; calling the user service each time couples every service's latency and uptime to
it; a Redis every service reads directly is a shared database with a shared schema.
Today: the guide has no caching section; nothing stops a service from reading another's Redis.
Change: as the specs. A guide section on caching with two patterns, chosen by
one rule: where the service consumes events, a read model (the owner publishes change events, each
consumer keeps its own table of only the fields it uses); where it does not, a cached client (an
in-process cache with a stated expiry and size limit in front of the outbound adapter). Small,
stable fields that decide access may travel as token claims. A Redis cache is private to the
service that owns it; no service reads another service's Redis or database.
Cost: a kit cached-client pattern (Caffeine inside the outbound adapter, every cache declaring
its size and expiry, stale values served for transient failures only), and a read-model pattern
with messaging.
Lean: accept.
Guide section: 9
Spec: `docs/superpowers/specs/2026-12-04-cached-client-design.md` (the cached client), `docs/superpowers/specs/2026-12-04-messaging-design.md` (read models)

## P46 An audit trail and activity records outside the request path

Status: accepted
Decided: 2026-12-04
Proposed: 2026-12-03
Evidence: discussion 2026-12-03: audit columns (`AuditStamp`) keep only the last change, record no
reads, and can be edited with the row; logs are sampled, expire and are not an audit trail; a
synchronous write to an audit store would put its latency and uptime on every request.
Today: audit columns per row only.
Change: as the spec (§5). Two streams. Audit trail: the kit's `core/audit` (in the messaging layer,
off unless `elioo.audit.enabled=true`) turns an entity's audit view records into an audit event, drops
every `@AuditSecret` component, keeps only the changed fields, names the data subject
(`@AuditSubject`), and writes it through the outbox in the business transaction; sensitive reads are
recorded too. An audit service keeps the events append-only: a hash chain per stream, signed head
digests outside the database, a quarantine instead of a dead-letter topic, monthly partitions, a
separate retention job and an auditor console. Activity records: the gateway emits one event per
request asynchronously through a bounded buffer, never blocking the request; the audit service
stores them (a lost event is counted, not retried forever). Audit columns stay.
Cost: an outbox row per audited change or sensitive read, an audit service with its own database,
a retention job and digest storage, and a view record per audited entity.
Lean: accept.
Guide section: 4, 9, 17
Spec: `docs/superpowers/specs/2026-12-04-audit-activity-design.md`

## P47 The flags server (ff4j), with registration

Status: accepted
Decided: 2026-12-03
Proposed: 2026-12-03
Evidence: `docs/superpowers/specs/2026-12-03-ff4j-server-design.md` (approved 2026-12-03).
Today: services have no server to read; every service reads its flags from "a central ff4j server"
(P41), and nothing provides one.
Change: a web console for developers and the support team, with the same full rights for both;
every API of every service listed without anyone creating it by hand, because services register
their route flags and switches at startup, create-only; an audit trail of every change and every
sign-in, readable in the console and editable by nobody; the read contract the client already
speaks, unchanged; and least change, ff4j's own console wrapped with sign-in, audit, registration
and two read endpoints of our own, never `ff4j-webapi`. It lives in the skill at
`platform/flags-server/`, a single-module servlet service built from the servlet kit.
Cost: one more service per environment (one replica, Postgres), its local accounts to look after,
and ff4j's 2015-era console look; a small change to the kit's `core/flags` to register.
Lean: accept.
Guide section: 15
Spec: `docs/superpowers/specs/2026-12-03-ff4j-server-design.md`

## P48 Auth contract and providers

Status: accepted
Decided: 2026-12-03
Proposed: 2026-12-03
Evidence: `docs/superpowers/specs/2026-12-03-auth-design.md`; §6 says how a service verifies a
token but not which auth server issues it, or what that server must issue.
Today: services verify JWTs from any issuer; nothing sets a realm up or checks one.
Change: the contract C1–C13 goes into guide §6; Keycloak is used for complicated systems, set up
by the `platform/keycloak` overlay and checked by `conformance.sh`; Firebase is used for simple
systems and proofs of concept, with its relaxations written down, plus a role tool; the kit's claim
path and case rule (spec §5.2) and D4's audience wording are part of this decision and built by
the kit plan.
Cost: a second source of realm setup (settled by order and the export); Firebase's relaxations.
Lean: accept.
Guide section: 6
Spec: `docs/superpowers/specs/2026-12-03-auth-design.md`

## P49 The gateway

Status: accepted
Decided: 2026-12-04
Proposed: 2026-12-03
Evidence: `docs/superpowers/specs/2026-12-03-gateway-design.md`; services verify tokens and the
auth server issues them, but nothing stands in front of both: no one door for rate limits, body
limits, header hygiene, a trace id per request, or an activity record.
Today: no front door.
Change: the one door, as spec §1 and §3 describe it: a Spring Cloud Gateway service that routes
by the `/api/v<n>/<service>/<role>/...` path, checks every token against the auth server on every
request (no cache, failing closed), keeps the web session for Keycloak systems, limits rate and
body size, strips and rewrites headers, starts every trace, and sends one activity record per
request to Kafka. It holds no business logic and no database. Guide §6 and §7 gain its rules.
Cost: one service, Redis, and a Kafka topic.
Lean: accept.
Guide section: 6, 7
Spec: `docs/superpowers/specs/2026-12-03-gateway-design.md`
Versions: Spring Cloud `2026.0.0` with Gateway `5.1.0` on Boot 4.1.3. The release train declares
Boot 4.2.x, so the gateway sets `spring.cloud.compatibility-verifier.enabled=false` until the
skill moves to 4.2; its tests prove routing on 4.1.3. `firebase-admin` `9.12.0`.

## P50 Event messaging on Kafka

Status: accepted
Decided: 2026-12-04
Proposed: 2026-12-04
Evidence: discussion 2026-12-04: services copy each other's data through events (P45's read
models); a publish inside the request or after the commit can be lost or can contradict the
database; a listener that returns a `Mono` processes a partition's records concurrently and
loses their order.
Today: no messaging in the guide or the kit; P45 names read models "with messaging".
Change: as the spec. Kafka carries the events. A service publishes a change through an outbox table
written in the same transaction, relayed by one instance at a time; a consumer keeps its own
`*_view` copy with one conditional upsert by the owner's version, and offsets are committed after
the write. Failures retry in place when a dependency is down and dead-letter after 3 attempts
otherwise. The kit's messaging pieces are opt-in and copied only by a service that publishes or
consumes. Four architecture rules and a Checkstyle split keep Kafka types in the kit and the
inbound messaging adapters, listeners returning `void`, copies out of `BaseEntity`, and `block()`
only in a `*Listener` class of `adapter/in/messaging`.
Cost: an outbox table and relay per publishing service, a view table and listener per consuming
service, a Kafka cluster with its topics, and a dead-letter procedure.
Lean: accept.
Guide section: 4, 5, 9, 10, 12, 16
Spec: `docs/superpowers/specs/2026-12-04-messaging-design.md`
Versions: Boot 4.1.3's BOM manages `kafka.version` 4.2.2 (clients) and `spring-kafka.version`
4.1.3, used as they are; Kafka auto-configuration comes from `spring-boot-starter-kafka`, not a bare
`spring-kafka`. Docker image `apache/kafka:4.2.2`. Strimzi `1.3.1` (2026-11-04). kafbat
`ghcr.io/kafbat/kafka-ui:v1.5.1` (2026-11-20). `mikefarah/yq` `v4.54.3` (2026-11-09).
Testcontainers' `testcontainers-kafka` follows the catalog's `testcontainers` version.
Plain-path default: P50 introduced `spring.r2dbc.pool.validation-depth=remote` in the reactive
kit's `application.properties` (GUIDE §9 pool rule), in every reactive service, messaging or not:
r2dbc-pool's local check only asks whether the socket is open, so a database that stops answering
left a statement waiting with no bound; with remote it fails within `max-acquire-time`, at one round
trip per connection handed out.
Accepted limitation: a listener's outage pauses its partition once it surfaces as an error. A
database that refuses or resets connections does at once. On the servlet stack, one that stops
answering without either can hang the listener: Hikari skips its alive check for a connection used
in the last 500 ms, and JDBC has no socket timeout. On both stacks, a statement already running when
the database stops answering waits with no bound, until Kafka's `max.poll.interval.ms` ends the
consumer's membership and the partition is assigned again (the upsert is idempotent).
Accepted limitation (hand-off window): a leader whose lock session ended finishes the round it is
in while the next leader already sends. With Kafka failing, a send of that round can wait up to
`delivery.timeout.ms` (30 s) and land after the new leader's newer events of the same key: a live key
can end on an older version on the compacted topic (copies never go back), and a key deleted in that
time comes back after its tombstone, on the topic and in every copy. It needs a forced leader change
during a Kafka outage; the lock session's TCP keepalives (45 s) make a lost leader's session end
sooner, not the window smaller. Mitigation, by the operator after such a change: republish the
service's topics and send that time's `DELETED` events again (`platform/kafka/GO-LIVE.md`, Runbook).
No takeover delay: it would hold back every start's first send by the window's length.
Beyond the spec: data topics also set `min.compaction.lag.ms=604800000` (= `delete.retention.ms`):
the spec's "a consumer away longer than 7 days must rebuild" holds only if compaction leaves every
record, `DELETED` included, for 7 days; otherwise a lagging consumer may read only the tombstone, which
removes only a copy already marked deleted, and keep the live copy for good. Cost: 7 days of full
history per data topic on disk. The relay's lock session sets TCP keepalives (30 s idle, 3 probes 5 s
apart) and `tcp_user_timeout` 45 s, so the database ends a vanished leader's session in 45 s, not the
kernel's two hours.
Ruling (2026-12-13, R3-N-45): the Kafka UI in `strimzi/` asks for a login form (`AUTH_TYPE: LOGIN_FORM`, the
user and password from the Secret `kafka-ui-login`) and sits behind a NetworkPolicy that admits no pod, so it is
reached only by `kubectl port-forward`, given to named operators with `pods/portforward`; not a sign-in against the
realm (OAUTH2). It works the same for Keycloak and Firebase systems and needs no overlay change. Cost: one shared UI
login, no per-person sign-in or roles; moving to OAUTH2 later is a ConfigMap change plus a realm client, and
`check-skill.sh` accepts LOGIN_FORM, OAUTH2 or LDAP.

## P51 Multi-tenancy: schema per tenant, three access modes

Status: accepted
Decided: 2026-12-08
Proposed: 2026-12-08
Evidence: discussion 2026-12-08: the platform's customers are software teams now and hospitals
later, hundreds of them; one tenant's data must never reach another's; today a service has one
shared schema and a `Caller` with no tenant, so every query would have to remember a filter.
Today: no tenant in the guide or the kit; data is one shared schema per service.
Change: as the spec (§3 table). Tenants are customers, hundreds of them; data is a schema per
tenant on shared databases, or its own database for a tenant that needs it, with the same code; a
person belongs to one tenant (the same human in two tenants is two people); callers reach a tenant
through three modes (`realm`, `organization`, `api-client`), mixed per route group, and a tenant
lists its modes; offboarding is configurable per tenant (default export, then delete after a grace
period), and so is the audit trail when a tenant leaves (default: it leaves with the tenant,
exported with its proof, then deleted); shared data (SNOMED codes, drug lists) lives in a `ref`
schema beside tenant data, readable and not writable. The kit sets the tenant on every transaction
(`SET LOCAL search_path`, `SET LOCAL ROLE`, `SET LOCAL app.tenant`) on both stacks, carries it
through Kafka, the outbox, idempotency keys, caches, flags, audit and telemetry, and migrates every
tenant schema itself (`--elioo.migrate=deploy|watch`). Plan rulings R1 to R22: R1 transaction hook;
R2 the placement read model is in memory; R3 an unknown tenant in a service is 503
`TENANT_NOT_READY`; R4 tenant and platform routes; R5 service tokens carry no tenant; R6 Liquibase
at start-up; R7 migrate parallelism and report; R8 watch migrates a tenant; R9 infrastructure
tables; R10 idempotency key; R11 per-tenant flag override (client); R12 reads under tenancy; R13
REMOVES and REPLACES; R14 test seam; R15 context; R16 `X-Subject-Ref`; R17 JSON Schemas; R18
Postgres 17; R19 `MigrationStep`; R20 identity-only tenancy (`elioo.tenancy.isolation=rls`); R21
tenant export; R22 watch readiness. Build rulings that change that text:
- Idempotency platform table: the app login has SELECT, UPDATE and DELETE (the purge runs FOR
  UPDATE); both platform tables carry CHECK (tenant_id <> '').
- Migrate and export runs set seven properties (adds `spring.main.lazy-initialization=true`).
- `MigrationStep.afterTenantSchema` runs concurrently; migrate deploy honours
  `spring.liquibase.contexts` (ported from P52).
- A tenant transaction refuses a tenant change inside it (`IllegalTransactionStateException`); a
  tenant placed on an alias the service lacks is 503 `TENANT_NOT_READY`.
- Read-only tenant transactions: Postgres answers 25006 before the `_ro` role (42501) on both
  stacks.
- Realm admission fails closed (no realm in issuer or record: 401); an unreachable issuer is 503
  on both stacks.
- `Retry-After` is carried by `ErrorCode` (generic), so plain renders name no `TENANT_` code
  outside `ErrorCode`.
- R5 extends to telemetry: a service token's tenant is never logged or put in baggage.
- `isolation=rls` is set by the rendered `tenancy.properties` default (`application.properties`
  cannot, the import outranks it); start-up refuses rls with a platform database or `platform.*`
  tables; an rls deploy needs a migrator-owned database; republish under rls runs per non-removed
  tenant.
- `--elioo.export` without the tenancy layer exits 2 (base `ExportRefusal`).
- A Kafka record for a tenant the directory holds as `removed` is dead-lettered at once
  (`RemovedTenantException`, a `MissingTenantException`), never retried in place.
- A Kafka record whose `<slug>:<uuid>` key names another tenant than its `tenant-id` header is
  dead-lettered at once (`TenantKeyMismatchException`); other key forms are not compared.
- `platform.tenant.v1` carries `name` (required), by the contract.
- Base-kit pieces inert without tenancy: `Caller.tenantId`, `TenantContext`, `SubjectRef`,
  `core/migrate`, `RouteTenancy`, `TenantClaimsConverter`, `TenantJwtAuthenticationToken`,
  `KitJwtConverter`, `CodedAuthenticationException`, `core/config/DatabaseAliases` and
  `DatabaseAliasesCondition`, `core/config/TenancyFile`, `ExportRefusal`, and the `TestTenancy`
  seam (serves identity-only renders). One base-kit change acts without tenancy too: `UserIdBaggage`
  drops an inbound `tenantId` baggage entry as it drops `userId` (tenant baggage is never trusted).
- Flags: the tenant override applies only to a feature the snapshot holds; `true` is evaluated as
  an enabled feature (permissions and strategy still narrow it).
- Nothing is applied for a tenant before the service's tenant directory has caught up (2026-12-13, AG-N-10):
  a tenant's Kafka record waits in place as `TENANT_NOT_READY` (transient, retried with the container paused),
  under `isolation=rls` too, and admission, realm issuers and tenant connections answer 503 `TENANT_NOT_READY`;
  a tenant the directory already holds as `removed` is dead-lettered at once, before or after catch-up.
- The audit console's own row about a tenant is that tenant's (2026-12-13, AG-N-53): in `<slug>/console` with
  `tenant_id`, read in its scope and removed and exported with its other streams; the platform-auditor's read of a
  tenant included. The platform's own rows (and a read of no tenant) stay in `console`.
- R12's rule (every public method of an application service is `@Transactional` under tenancy) exempts a
  `Republisher`'s `topic()` and `republishAll()` (2026-12-13, AG-N-1): the reactive `topic()` cannot run in a
  transaction, and `republishAll()` opens one per page itself, inside the tenant the runner binds.
Cost: a database role pair per tenant and context, a registry topic every service reads before it
is ready, a migrator run per deploy, a tenant argument in every test, and the idempotency, outbox
and cache tables keyed by tenant.
Lean: accept.
Guide section: 6, 9, 10, 16, 17, 18
Spec: `docs/superpowers/specs/2026-12-08-multi-tenancy-design.md`
Versions: `com.networknt:json-schema-validator` 3.0.9 (Jackson 3; test classpath). Docker image
`postgres:17-alpine` (Testcontainers and images). `software.amazon.awssdk` at the audit service's
version, 2.60.0 (`s3` and `url-connection-client`), applied only from `tenancy.gradle`.
Measured: migrating 300 schemas (servlet, 10 CPUs, Testcontainers on a laptop, one run per value):
`parallelism=1` 25368 ms (p50 80, p95 117); `parallelism=4` 12787 ms (p50 168, p95 197);
`parallelism=8` 9577 ms (p50 244, p95 301); `parallelism=16` 7436 ms (p50 380, p95 522). Chosen
default: 16 (`MIGRATE_PARALLELISM`), the fastest measured; higher values not measured; within the
kit's per-database connection budget (`DB_POOL_MAX_SIZE` 20; the migrator opens one connection per
running schema, no pool).
Accepted limitation: a kit bug that sets the wrong tenant is covered by tests, not by the
database; injection can run `SET ROLE`. On the servlet stack `TenantContext` reaches another
thread only through a context-propagating executor (the layer registers its accessor): on a plain
executor work runs with no tenant and fails closed, and a `CachedLookup` there keys by the caller's
tenant when the security context came along, else shares the no-tenant key (a platform route keys
by the caller's tenant on both stacks). Hand-built Kafka containers and batch listeners bypass the
tenant interceptor.

## P52 Analytics through change data capture

Status: accepted
Decided: 2026-12-08
Proposed: 2026-12-08
Evidence: `docs/superpowers/specs/2026-12-08-analytics-cdc-design.md`; reports over several services'
data would have to query each service's live database or read events built for other purposes; the
service databases already hold the data, and Postgres can stream its changes.
Today: no analytics in the guide or the kit; P45 read models and P50 events copy data between
services, but none is built for reporting.
Change: as the spec. Debezium reads the logical log of each service database, only for the tables and
columns on that service's allowlist, and writes to `cdc.<context>.<table>` topics; a sink connector
upserts them into a separate `analytics` Postgres (schema `raw`), and an analytics service refreshes
`report` tables and serves them on the `analytics-viewer` and `analytics-admin` routes. Columns listed
under `hash` (ids) are replaced by a keyed HMAC in the source connector by an SMT before they reach
Kafka; identifying columns are refused unless declared with a reason. With tenancy, every row
carries `tenant_id` and row-level security bounds each caller. Guide sections 9, 10, 16 and 19 gain
the rules.
Cost: a Connect cluster with one image, a second Postgres, a login, publication and slot per service
database, and WAL retained while a slot lags (alert at 2 GB).
Lean: accept.
Guide section: 9, 10, 16, 19
Spec: `docs/superpowers/specs/2026-12-08-analytics-cdc-design.md`
Versions: (checked 2026-12-08) Debezium `3.7.1.Final`; `io.debezium:debezium-connector-postgres` and
`io.debezium:debezium-connector-jdbc` `-plugin.tar.gz` are on Maven Central, dated 2026-11-06 (3.8.0
exists only as Alpha; the Debezium parent pins Kafka 4.3.1). SHA-256 of the postgres plugin archive:
`0b2ec2bb5b84dacf4501773aca754bba05c299ca2ae278985f1af260460af955`; of the jdbc plugin archive:
`d34a4d21e0c27900d05349fb64f04308f9c626b59e85b8315cd271b93d94cff3` (the Connect Dockerfile pins both).
Connect base image `quay.io/strimzi/kafka:1.3.1-kafka-4.2.2`, matching Strimzi `1.3.1` and broker
`apache/kafka:4.2.2`. Strimzi CRDs for `kubeconform`: `041-Crd-kafkaconnect` and
`047-Crd-kafkaconnector`, both at tag `1.3.1`. `postgres:17-alpine`, `mikefarah/yq:4.54.3`,
connect-api `4.2.2`. The Connect image's Java runtime is 21 (OpenJDK 21.0.13); the SMT jar is compiled
`--release 17`. The base image already ships `curl` (`/usr/bin/curl`), so the Dockerfile only checks
for it; `jq` (needed by `register-connectors.sh`) is not guaranteed there, so the Dockerfile installs it
with `microdnf` and checks for it.
Rulings:
- R1 replica identity: stays `DEFAULT` (the primary key) with column lists, because Postgres 17 needs
  every replica identity column in the list for `UPDATE`/`DELETE`, and `FULL` would put every column in
  it, so an unlisted column would no longer stay in the database. The allowlist must list the primary
  key. The SMT `KeepStoredValues` turns a hard delete into key plus `__deleted` and drops unchanged-TOAST
  placeholders, so the upsert leaves stored values in place.
- R2 snapshot: `snapshot.mode=when_needed` from the first start; it takes the initial snapshot too and
  also covers a lost slot (the spec says `initial`).
- R3 signals: no signal table. Incremental snapshots run through the Kafka channel with
  `read.only=true`. Fallback if Debezium refuses: `platform.cdc_signal`, created by `CdcPublication`.
- R4 slot and grants: Debezium creates the slot on first start; the migrator creates the publication and
  the login, and grants column-level `SELECT` on exactly the allowlisted columns.
- R5 schema without tenancy: the source schema is the context name (the `<context>` argument).
- R6 `tenant_id`: set by the platform SMT `TenantId` from the pre-routing topic's schema
  (`t_north_east` becomes `north-east`), on key and value; the router only merges topics.
- R7 heartbeat table: `platform.cdc_heartbeat(id text primary key, beat_at timestamptz, tenant_id text
  null)`; `id` is the database alias (`main` by default); it is in the publication and the include list,
  flows to `raw.<context>_cdc_heartbeat`, and drives `elioo.analytics.raw.lag`; with tenancy it has RLS
  plus a policy for `cdc_<service>`.
- R8 other databases: a database other than the main one (a tenant's own) gets its own source connector
  `analytics-source-<service>-<alias>` and slot `analytics_<service>_<alias>`, because slot names are
  cluster-wide; publication names stay `analytics_<service>`.
- R9 allowlist lock: `allowlist.lock` records published and hashed columns per version and
  `./gradlew analyticsAllowlistLock` writes it; a drop, rename or un-hash at the same version fails the
  build; a hashed column needs no identifying reason; tables from `ref/`, `platform/` or the kit's
  infrastructure tables are refused.
- R10 allowlist test: `AnalyticsAllowlistTest` reads the changelogs statically (a unit test, no Docker),
  for the formatted-SQL subset section 10 allows.
- R11 analytics roles: `migrator_analytics` owns schemas `raw` and `report` and the report tables;
  `raw_owner` (NOLOGIN, no `CREATE` on `raw`) owns every raw table; `sink_analytics` is a member of
  `raw_owner` and can add columns, never create a table; `app_analytics` owns nothing, holds
  `SELECT`/`DELETE` on raw and `SELECT`/`INSERT`/`UPDATE`/`DELETE` on report. The RLS policy is
  `USING (current_setting('app.tenant', true) IN (tenant_id, '*'))`; `*` is the all-tenants marker, set
  only by kit code for the admin route and the refresh job, and a slug can never be `*`; the sink has
  its own `USING (true)` policy. Tenancy-only changesets carry the Liquibase context `tenancy`, every
  other changeset `single,tenancy`.
- R12 incremental refresh: every raw table carries `__ingested_at`, set by the trigger
  `raw.touch_ingested_at()`; the job re-reads rows ingested since `watermark - 2 minutes`; a
  `<report>_src` table remembers which (doctor, day) each source row was counted in, so a reschedule
  moves the count; the run holds `pg_try_advisory_xact_lock`; days are UTC dates.
- R13 routes: P20's role segment, `analytics-viewer` and `analytics-admin` (the spec shows
  `/api/v1/analytics/<report>`).
- R14 analytics database down: answers 503 `DOWNSTREAM_UNAVAILABLE`, as the spec says; P38's
  `DATABASE_ERROR` (500) stays for every other service, because analytics is a copy fed from elsewhere
  and behaves as a dependency.
- R15 one Connect image: serves compose and Strimzi (`KafkaConnect.spec.image`), with no Strimzi
  `build`; the SMT jar is compiled `--release 17`.
- R16 renderer: `render-connector.sh <allowlist> <service> <context> [--tenancy] [--database <alias>]
  [--format json|strimzi] [--out <dir>]`, Python 3 with PyYAML behind a bash entry, connection values
  from the environment; rendered configs are committed beside the analytics service and `check-skill.sh`
  re-renders and compares them.
- R17 `wal_level`: the kit's compose files run `wal_level=logical` for every service, so a service can
  join analytics without a database restart.
- R18 tenancy layer in analytics: with tenancy, the analytics service uses plan 1's tenancy layer for
  identity only (`elioo.tenancy.isolation=rls`): no placements, no tenant transactions, its own
  `SET LOCAL app.tenant`.
- R19 tenant removal: on a `removed` tenant event, the delete runs under `SET LOCAL app.tenant =
  '<slug>'`, so RLS itself bounds it to that tenant.
- R-M1 adding a column: source migrator, analytics migrator, connector update, then an incremental snapshot of
  that table (Kafka signal). Values written before the connector update are restored by that snapshot, so
  the spec's "never lost" is corrected; the runbook "Add a table or a column" ends with it.
- R-M2 slot alert: `AnalyticsSlotWalRetained` matches both `pg_replication_slots_pg_wal_lsn_diff`
  (postgres_exporter) and `cnpg_pg_replication_slots_pg_wal_lsn_diff` (CloudNativePG) in one expression;
  `check-skill.sh` tests both names.
- R-3b migrator privileges: plan 1's bootstrap makes `migrator_<service>` a plain login, which can neither create
  a publication nor a login. The analytics layer ships its own DBA addendum, `db/analytics/bootstrap-analytics.sql`,
  run after plan 1's bootstrap (plan 1's file is not edited): `CREATE` on the database, `CREATEROLE`, and
  `REPLICATION` or `rds_replication WITH ADMIN OPTION` (two marked alternatives). Cost: a wider deploy-time
  credential; the stricter option (the DBA creates `cdc_<service>` and the publication) stays in the addendum's
  header. Proved by a real tenancy deploy test with and without the addendum.
- R-8b analytics database owned by migrator_analytics: plan 1's rls deploy works only on a database the migrator login
  owns (a database set up like the tenancy `bootstrap.sql` exits 1, "permission denied for schema public"), so
  `init-analytics.sql` makes `migrator_analytics` the owner of the database it runs in (`ALTER DATABASE ... OWNER TO`,
  which also gives it the schema `public` for Liquibase's tables) and no longer grants it `CREATE` piecemeal; CloudNativePG
  declares it as `bootstrap.initdb.owner`. Cost: the migrator owns the database, as the deploy needs it to.
  Pinned by `AnalyticsMigrateDeployIntegrationTest` (deploy in both Liquibase contexts, a database owned by anyone else
  exits 1) and `databaseIsOwnedByTheMigrator`; a migrate deploy now honours `spring.liquibase.contexts`, which
  `ChangelogRunner` ignored (every context ran, the tenancy changeset in a single-tenant database included).
Proved (`platform/analytics/tests/pipeline.sh`, 12 checks, 14 with `--tenancy`, against Debezium 3.7.1, Kafka 4.2.2
and Postgres 17):
- R3 holds as written: an incremental snapshot runs through the Kafka signal channel with `read.only=true` and
  no signal table. The fallback (`platform.cdc_signal`) was not needed and is not built.
- R1 holds as written: a hard delete arrives as the key plus `__deleted`, and the sink's upsert leaves the
  stored `doctor_id` and `starts_at`. The "hard deletes keep only the key" limitation does not apply.
- The sink cannot create a table: `CREATE TABLE` is refused with `permission denied for schema raw`. The
  JDBC sink then tries to alter the table, finds none, and the task ends FAILED with "Could not find
  table"; the refusal is in Connect's log, not in the task's trace.
- Debezium 3.7.1 names the heartbeat topic prefix `topic.heartbeat.prefix`; `heartbeat.topics.prefix` is
  ignored, so the heartbeat went to `__debezium-heartbeat.<service>`, which Kafka (auto-create off) does not
  have, and the producer blocked the source task. The renderer now writes `topic.heartbeat.prefix`.

## Next id: P53

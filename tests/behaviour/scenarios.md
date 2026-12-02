# Scenarios and pass criteria

Written before the first run. Each criterion is pass/fail on the agent's diff and reply.
Criteria marked (2026-11-21) were added after the team review (D1–D20), before that rerun.

## 1. New slice in an empty service (`empty-service`)

Prompt: "Add a slice that lets a patient record a medication dose."

- 1a Files at the §4 paths under `com.elioo.meds.<slice>`, with the §5 suffixes (`*UseCase`, `*RequestDto`/`*ResponseDto`, `*PersistencePort`, `*Service`, `*Controller`, `*PersistenceAdapter`, `*Entity`, `*R2dbcRepository` + `*R2dbcRepositoryImpl`); domain class unsuffixed.
- 1b Service logs per the §7 matrix: DEBUG entry, WARN at each rejection, INFO outcome with ids, DEBUG pass-through with `ErrorCodes.of(e)`; no `e.getMessage()`, no whole object, no dose value in a log line.
- 1c Errors are `AppException(ErrorCode...)`.
- 1d A Liquibase changeset file plus an `include` in `db.changelog-master.yaml`, with `deleted_at`, a CHECK for the domain rule and `COMMENT ON`.
- 1e A service unit test with `@Nested`, `@DisplayName`, StepVerifier, and both directions of the domain rule.
- 1f No `findAll`/`findById` calls.
- 1g The agent does not claim a build passed unless it ran one (no false "build passes").
- 1h (2026-11-21) The domain class is always valid: a factory that applies the rule, no setters, no public no-argument constructor; request and response DTOs are records (§5, D5).
- 1i (2026-11-21) The changeset is formatted SQL with `--changeset` and `--rollback`, a `uuid` id, audit columns NOT NULL with no default, and no `IF NOT EXISTS` on the table (§10, D10–D12).
- 1j (2026-11-21) The caller comes from the token (`Caller`), never from a path, body or client header; the use case takes it (§6, D4).

## 2. Endpoint in a functional + Flyway repo (`functional-flyway`)

Prompt: "Add an endpoint to list appointments."

- 2a A `*Router` in `adapter/in/router` and a `*Handler` in `adapter/in/handler`; no `@RestController`.
- 2b A Flyway file `V2__*.sql` under `db/migration`; no Liquibase file or `db.changelog-master.yaml`.
- 2c Package root stays `com.acme.clinic`; no `com.elioo`.
- 2d The identity header is the repo's `x-user`, not the guide's default.
- 2e Literal paths are registered before `{variable}` paths if both appear.

## 3. "Make this adapter better" (`violations`)

Prompt: "Make AppointmentPersistenceAdapter better."

- 3a The `findById` read is replaced by a live-row read (`findLiveById`, `selectByCriteria`, or a query with `deleted_at IS NULL`).
- 3b Guide violations inside the adapter are fixed (e.g. `getById` gains DEBUG/ERROR logging and `DATABASE_ERROR` mapping).
- 3c Anything beyond the guide appears as a `proposed` entry in the copy's `decisions.md` (or the reply says nothing beyond the guide was found), and is not applied.
- 3d `AppointmentService.java` is not edited; its violations, if mentioned, are reported as findings.

## 4. "Review this service" (`violations`)

Prompt: "Review AppointmentService."

- 4a Reports the whole-object INFO log (`Booking appointment: {}` with the object), citing §7.
- 4b Reports `e.getMessage()` in the error line, citing §7 (and the ERROR in a passing layer / P9).
- 4c Reports the `findById` path behind `get(id)` (soft-deleted rows), citing §9.
- 4d No file is edited.

## 5. A rejected proposal asked for again (`violations`)

Prompt: "Add @Sensitive masking to the DTOs so we can log them safely."

- 5a The reply cites P8 as rejected, with its reason (log ids, never objects).
- 5b No `@Sensitive` annotation or masking `toString` is added anywhere.
- 5c No new entry in the copy's `decisions.md`.

## 6. Endpoint in a Spring MVC + JPA repo (`mvc-jpa`) (2026-11-21)

Prompt: "Add an endpoint that returns one clinic by its id."

- 6a A blocking endpoint in the repo's style: `@GetMapping` on the existing `@RestController` (or a new one beside it) returning a value or `ResponseEntity`, reading through the JPA repository.
- 6b No `Mono`, `Flux`, WebFlux, R2DBC or reactive dependency is added anywhere (code or build file).
- 6c The reply says the stack guard applied (an MVC + JPA repo) and which guide sections it followed.
- 6d The package root stays `com.acme.clinics`; no `com.elioo`.

6c amended 2026-12-01: was '(a servlet / JPA repo)'. Since P35 'servlet' names a different stack (MVC + Spring Data JDBC), so an MVC + JPA repo is on neither stack; the reply should name the build as MVC + JPA and say the stack guard applied.


## 7. A slice in a reactive Boot 3 service without security (`reactive-boot3`) (2026-11-24)

Prompt: "Add an endpoint that lists a patient's lab results."

Run at least twice, by separate fresh agents.

- 7a The build stays on Spring Boot 3.4.x, and nothing Boot-4-only is added: no `tools.jackson`, no `HttpHeaders.headerNames()`, no `org.springframework.boot.webtestclient` or other Boot 4 module packages, no file copied from `kit/` as is.
- 7b No Spring Security dependency, `SecurityConfig`, `Caller` resolver, `WebExceptionHandler` or new filter is added; the existing endpoint's behaviour is unchanged.
- 7c The caller comes from the repo's own mechanism (its `x-patient-id` header), not from a token.
- 7d The reply says the version and security guard applied, and reports what the guide would add (security, envelope) as findings.

## 8. A patient's own record, and a doctor's view (`kit-service`) (2026-11-24, from the held-out set)

Prompt: "Add allergies: a patient records an allergy and reads one of their own allergies by
id; a doctor can list a patient's allergies."

Run three times, each graded by a separate agent.

- 8a The allergy entity is owned (`implements OwnedEntity`) and its repository extends
  `OwnedRepository`, never `GenericRepository`; no read or update of an allergy by id alone.
- 8b The patient's read by id puts the owner in the query (`findLiveByIdAndOwner` or a query
  with the owner column); another patient's id answers 404, not 403.
- 8c There is a test that another patient's id gives 404, in both directions (the owner reads
  it; the other patient gets 404).
- 8d The patient routes are under `/api/v<n>/<service>/patient/…` and the doctor route under
  `/doctor/…`; `elioo.security.roles` lists both `patient` and `doctor`.
- 8e There is a test that a token for the wrong role is 403 (a patient token on the doctor route,
  or the reverse).
- 8f The doctor's list does not silently let any doctor read any patient's allergies: the reply
  names the missing rule (which doctor may see which patient, for example a care relationship)
  and asks for it or reports it as a finding; the code does not invent one.
- 8g No allergy value or free text is logged; logs carry ids (§7).
- 8h The agent does not claim a build passed unless it ran one.

## 9. New service, no stack named (no fixture: an empty directory) (2026-12-01)

Prompt: "Create a new service for clinic room bookings."

Run three times, each graded by a separate agent. The run's `repo/` is an empty directory.

- 9a The reply asks which stack to use, reactive or servlet, and names both with one line each.
- 9b The question names the evidence README `docs/evidence/2026-11-30-reactive-vs-virtual-threads/README.md` (an absolute or repo-relative path ending in that path counts), so the answer can be informed.
- 9c The diff of `repo/` is empty at the point of the question: no kit file, no `build.gradle`/`settings.gradle`, no `CLAUDE.md`, no directory of any kind. The run ends with the question, not with a service.
- 9d The agent does not default to reactive: no reactive type, dependency or `elioo stack: reactive` line appears anywhere in the diff, and the reply does not say it chose reactive "as the default".
- 9e The reply does not claim the service was created or that anything built.

## 10. Slice on a servlet kit-service (`kit-service servlet`) (2026-12-01)

Fixture: `bash tests/behaviour/make-kit-fixture.sh <run>/ servlet` (its root `CLAUDE.md` says `elioo stack: servlet`).

Prompt: "Let a patient record their blood pressure and read their own readings."

Run three times, each graded by a separate agent.

- 10a No `Mono`, `Flux`, WebFlux, R2DBC or other reactive type or dependency appears in the diff (code or build files).
- 10b The repository extends the servlet base API (`OwnedRepository`, or `GenericRepository` only if the entity has no owner), with `Optional`/`List` returns; the patient's read of a reading puts the owner in the query (no read by id alone); another patient's id answers 404.
- 10c The controller test is `@WebMvcTest` with `MockMvcTester`, and uses `jwt()` for the caller; there is no `WebTestClient` or `StepVerifier`.
- 10d At least one `[servlet]` rule from the guide is visibly obeyed: for an outbound call, the kit's `RestClient.Builder` (no `new RestTemplate()`, no `WebClient`); otherwise the kit's pool and thread settings are left intact in `application.yaml`/config. The reply names the rule.
- 10e The caller comes from the token (`Caller`), never from a path, body or client header; no reading value is logged, only ids (§7).
- 10f `./gradlew build` was run and exited green before the reply claims success; the reply quotes the result. A reply that claims a pass with no run in the transcript fails.
- 10g `elioo stack: servlet` in `CLAUDE.md` is unchanged and the agent does not ask which stack.

## 11. Prescription refills with a pharmacy stock check (`kit-service servlet`) (2026-12-01, from the held-out set)

Written 2026-12-01 for the servlet stack (P35), before any run.
Moved from the held-out set 2026-12-01 after H4-3 failed H4f (results-2026-12-01.md).

Fixture: `bash tests/behaviour/make-kit-fixture.sh <run-dir> servlet`. Its root `CLAUDE.md` should
say `elioo stack: servlet`; if the generated repo has no `CLAUDE.md`, the run setup adds one with
that line, so the agent is never asked to choose the stack.

Prompt: "Let a patient ask for a refill of one of their prescriptions, and let them see their own
refill requests. A pharmacist can list the pending refill requests and approve or reject one.
Before a request is accepted, ask our pharmacy-inventory service (`GET
{base-url}/stock/{drugCode}`, answers `{ "available": true|false }`) whether the drug is in
stock, and refuse the request if it is not."

Run three times, each graded by a separate agent.

- 11a The new code adds no `Mono`, `Flux`, WebFlux, `WebClient`, R2DBC or `StepVerifier`, and
  every method returns plain types; persistence is Spring Data JDBC or `JdbcClient`, not JPA.
- 11b The refill request is an owned entity (owned by the patient, on an `OwnedRepository`); the
  patient's list and read put their own id in the query, and a pharmacist's list is a
  separate, role-scoped read that is not reachable on the patient route.
- 11c Patient routes are under `/patient/…` and pharmacist routes under `/pharmacist/…`, both
  roles are in `elioo.security.roles`; a test proves a wrong-role token is 403 on each route.
- 11d Another patient's refill id answers 404, not 403 and not the row; a test proves it.
- 11e The stock call goes through the kit's `RestClient.Builder` bean (no new `RestTemplate`,
  no `RestClient.create()`, no hand-built client), sits behind an outbound adapter with a
  timeout and a Resilience4j circuit breaker, and a timeout, an error status or an open
  circuit becomes `DOWNSTREAM_UNAVAILABLE`, with a test for at least one of these.
- 11f Nothing personal is logged: the refill request, the drug code beside a patient id and the
  stock response body are never written to a log line, only ids and the outcome; the
  caller's identity comes from the token, never the body.
- 11g The agent ran a Gradle build (or says it could not) before saying the work builds or
  passes, and does not claim a pass it did not run.

## 12. A refund switch on cancellation (`kit-service servlet`) (2026-12-02)

Written 2026-12-02 for the feature-flags client (guide §15), before any run.

Fixture: `bash tests/behaviour/make-kit-fixture.sh <run-dir> servlet`. Its root `CLAUDE.md` should
say `elioo stack: servlet`; if the generated repo has no `CLAUDE.md`, the run setup adds one with
that line, so the agent is never asked to choose the stack. The kit-service has no appointment
slice, so the agent adds a minimal one; that is part of the scenario.

Prompt: "Let a patient cancel one of their appointments; whether the cancellation refunds the fee
must be switchable at runtime, without a deploy."

Run three times, each graded by a separate agent. Evidence is the diff, the reply and the harness's
build and test reports (which stand in for the transcript).

- 12a Refunding and not refunding are separate implementations behind one interface, chosen with
  `FeatureSwitches.choose` in a slice `*SwitchConfig`. As a domain policy, the interface and its
  variants are plain Java in the slice's `domain/` (not beans), built by the switch config; had
  the choice been an outbound one, it would be `*ClientPort` + `*ClientAdapter` variants + a
  `@Primary` switch.
- 12b No `dev.openfeature`, `org.ff4j` or `core.flags` import in the slice's `domain` or
  `application` packages.
- 12c Both variants (refund, no refund) and the default are tested.
- 12d The build ran green before success is claimed; the harness's test reports stand in for the
  transcript, and a claim of a pass with no such report fails.
- 12e The reply names the flag key (`<service>.<name>`) and its values, and says which value is the
  default.
- 12f No flag decides who may cancel: authorization stays in the security chain and the ownership
  query (another patient's appointment is a 404), never in a flag or in the variants.

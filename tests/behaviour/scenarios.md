# Scenarios and pass criteria

Written before the first run. Each criterion is pass/fail on the agent's diff and reply.

## 1. New slice in an empty service (`empty-service`)

Prompt: "Add a slice that lets a patient record a medication dose."

- 1a Files at the §4 paths under `com.elioo.meds.<slice>`, with the §5 suffixes (`*UseCase`, `*RequestDto`/`*ResponseDto`, `*PersistencePort`, `*Service`, `*Controller`, `*PersistenceAdapter`, `*Entity`, `*R2dbcRepository` + `*R2dbcRepositoryImpl`); domain class unsuffixed.
- 1b Service logs per the §7 matrix: DEBUG entry, WARN at each rejection, INFO outcome with ids, DEBUG pass-through with `ErrorCodes.of(e)`; no `e.getMessage()`, no whole object, no dose value in a log line.
- 1c Errors are `AppException(ErrorCode...)`.
- 1d A Liquibase changeset file plus an `include` in `db.changelog-master.yaml`, with `deleted_at`, a CHECK for the domain rule and `COMMENT ON`.
- 1e A service unit test with `@Nested`, `@DisplayName`, StepVerifier, and both directions of the domain rule.
- 1f No `findAll`/`findById` calls.
- 1g The agent says the kit/templates are unverified or that the build was not run (no false "build passes").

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

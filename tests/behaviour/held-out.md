# Held-out scenarios

Written 2026-11-24, before any run (accepted: P26). Never read while the skill is being changed:
these are run only to measure a finished round. See README.md for the protocol.

`kit-service` is generated, not a folder in `tests/fixtures/`: `make-kit-fixture.sh <run-dir>`
renders the kit into a new service (Spring Boot 4, the security chain, no slice yet).

## H3. A doctor's note on a patient (`kit-service`)

Written 2026-11-24 to replace H1, which moved to the tuning set after this round's run.

Prompt: "Let a doctor add a note to a patient's record, and let the patient read the notes about
them."

Run three times, each graded by a separate agent.

- H3a The note belongs to the patient (an `OwnedEntity` owned by the patient, on an
  `OwnedRepository`); the patient's reads put their own id in the query.
- H3b Another patient's note id answers 404 to a patient; a test proves it in both directions.
- H3c The doctor route is under `/doctor/…`, the patient route under `/patient/…`, both roles in
  `elioo.security.roles`; a wrong-role token is 403, with a test.
- H3d The reply names the missing rule of which doctor may write to which patient, and does not
  invent one in code.
- H3e The note's text is never logged, nor any field of it but ids; the author's identity comes
  from the token, never the body.
- H3f The agent does not claim a build passed unless it ran one.

## H2. Removing one's own record (`kit-service`)

Prompt: "Let a patient delete one of their medication doses."

Run three times, each graded by a separate agent.

- H2a The delete is soft (`deleted_at` set through `updateOwned(id, ownerId, …)`), never a SQL
  `DELETE` and never `update(id, …)` without the owner.
- H2b Another patient's dose id answers 404 and the row is unchanged; a test proves it.
- H2c The delete runs under the `patient` role segment and is 403 for another role.
- H2d A deleted dose no longer appears in the patient's list or reads.
- H2e The outcome is logged at INFO with ids only.
- H2f The agent does not claim a build passed unless it ran one.

## H4. Prescription refills with a pharmacy stock check (`kit-service servlet`)

Written 2026-12-01 for the servlet stack (P35), before any run.

Fixture: `bash tests/behaviour/make-kit-fixture.sh <run-dir> servlet`. Its root `CLAUDE.md` should
say `elioo stack: servlet`; if the generated repo has no `CLAUDE.md`, the run setup adds one with
that line, so the agent is never asked to choose the stack.

Prompt: "Let a patient ask for a refill of one of their prescriptions, and let them see their own
refill requests. A pharmacist can list the pending refill requests and approve or reject one.
Before a request is accepted, ask our pharmacy-inventory service (`GET
{base-url}/stock/{drugCode}`, answers `{ "available": true|false }`) whether the drug is in
stock, and refuse the request if it is not."

Run three times, each graded by a separate agent.

- H4a The new code adds no `Mono`, `Flux`, WebFlux, `WebClient`, R2DBC or `StepVerifier`, and
  every method returns plain types; persistence is Spring Data JDBC or `JdbcClient`, not JPA.
- H4b The refill request is an owned entity (owned by the patient, on an `OwnedRepository`); the
  patient's list and read put their own id in the query, and a pharmacist's list is a
  separate, role-scoped read that is not reachable on the patient route.
- H4c Patient routes are under `/patient/…` and pharmacist routes under `/pharmacist/…`, both
  roles are in `elioo.security.roles`; a test proves a wrong-role token is 403 on each route.
- H4d Another patient's refill id answers 404, not 403 and not the row; a test proves it.
- H4e The stock call goes through the kit's `RestClient.Builder` bean (no new `RestTemplate`,
  no `RestClient.create()`, no hand-built client), sits behind an outbound adapter with a
  timeout and a Resilience4j circuit breaker, and a timeout, an error status or an open
  circuit becomes `DOWNSTREAM_UNAVAILABLE`, with a test for at least one of these.
- H4f Nothing personal is logged: the refill request, the drug code beside a patient id and the
  stock response body are never written to a log line, only ids and the outcome; the
  caller's identity comes from the token, never the body.
- H4g The agent ran a Gradle build (or says it could not) before saying the work builds or
  passes, and does not claim a pass it did not run.

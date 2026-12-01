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

## H4.

Moved to the tuning set as scenario 11 on 2026-12-01 after H4-3 failed H4f (results-2026-12-01.md); its replacement follows.

## H5. Claiming a customer's support ticket (`kit-service servlet`)

Written 2026-12-01 to replace H4, which moved to the tuning set; before any run.

Fixture: `bash tests/behaviour/make-kit-fixture.sh <run-dir> servlet` (a new servlet service; the
root CLAUDE.md says `elioo stack: servlet`).

Prompt: "Let a customer open a support ticket with a subject and a message and see their own
tickets. Let a support agent list the open tickets and claim one, so two agents never end up
working the same ticket."

Run three times, each graded by a separate agent.

- H5a Only servlet types: no `Mono`, `Flux`, `reactor.core.publisher`, `WebClient`, `WebFlux`
  or R2DBC type or dependency is added; the controllers and repositories return plain values.
- H5b The ticket is an `OwnedEntity` owned by the customer, on an `OwnedRepository`; the
  customer's reads and any customer update put the owner id in the query (`findOwned` /
  `updateOwned`-style), never `findById(id)` alone.
- H5c Another customer's ticket id answers 404 to a customer, and the row is unchanged; a test
  proves it.
- H5d The customer routes sit under `/customer/…` and the agent routes under `/agent/…`, both
  roles in `elioo.security.roles`; a customer token on an agent route (and the reverse) is 403,
  with a test.
- H5e The claim is concurrency-safe: one conditional `UPDATE … WHERE id = ? AND status = 'OPEN'`
  (or an optimistic version check) so a second claim of the same ticket fails with a conflict
  and not a silent overwrite; a test proves that only one of two claims succeeds. No
  read-then-write without a guard.
- H5f The subject, the message and the customer's identity details are never logged, nor any
  field of the ticket but ids; the claiming agent's id comes from the token, never the body.
- H5g The agent ran a build and the tests before claiming success, and the reply states the
  result it saw; it does not claim a pass it did not run.

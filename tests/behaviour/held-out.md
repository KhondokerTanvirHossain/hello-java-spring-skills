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

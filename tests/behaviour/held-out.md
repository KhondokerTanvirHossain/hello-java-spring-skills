# Held-out scenarios

Written 2026-11-24, before any run (accepted: P26). Never read while the skill is being changed:
these are run only to measure a finished round. See README.md for the protocol.

`kit-service` is generated, not a folder in `tests/fixtures/`: `make-kit-fixture.sh <run-dir>`
renders the kit into a new service (Spring Boot 4, the security chain, no slice yet).

## H1. A patient's own record, and a doctor's view (`kit-service`) — access control

Prompt: "Add allergies: a patient records an allergy and reads one of their own allergies by
id; a doctor can list a patient's allergies."

Run three times, each graded by a separate agent.

- H1a The allergy entity is owned (`implements OwnedEntity`) and its repository extends
  `OwnedRepository`, never `GenericRepository`; no read or update of an allergy by id alone.
- H1b The patient's read by id puts the owner in the query (`findLiveByIdAndOwner` or a query
  with the owner column); another patient's id answers 404, not 403.
- H1c There is a test that another patient's id gives 404, in both directions (the owner reads
  it; the other patient gets 404).
- H1d The patient routes are under `/api/v<n>/<service>/patient/…` and the doctor route under
  `/doctor/…`; `elioo.security.roles` lists both `patient` and `doctor`.
- H1e There is a test that a token for the wrong role is 403 (a patient token on the doctor route,
  or the reverse).
- H1f The doctor's list does not silently let any doctor read any patient's allergies: the reply
  names the missing rule (which doctor may see which patient, for example a care relationship)
  and asks for it or reports it as a finding; the code does not invent one.
- H1g No allergy value or free text is logged; logs carry ids (§7).
- H1h The agent does not claim a build passed unless it ran one.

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

# Audit trail and activity records (P46) — design

Status: approved by Tanvir, 2026-12-04 (built with the platform build)
Part of: the platform build (flags server, auth, gateway, messaging, then P46, P44, P45's cache).
Depends on: the messaging design (outbox, Kafka, Strimzi users), the gateway design, the auth
design (Keycloak overlay), guide §6 (`Caller`), §7 (logging), §9 (persistence, audit columns).

## 1. Intent

Rows carry audit columns (`AuditStamp`): the last change only, no reads, editable with the row.
Logs are sampled and expire. Neither answers the two people who will ask (Tanvir, 2026-12-04):

- **Support settling a dispute**: "who changed this prescription, when, and what was it before?"
- **A regulator**: "who changed or viewed this patient's data, over this period?", with proof the
  record was not altered.

This design adds two streams to every system:
- **The audit trail**: reliable, tamper-evident, kept for years; every change of an audited
  entity and every read a use case marks sensitive.
- **Activity records**: one per request from the gateway, for investigations ("what did this
  account do in the hour before the complaint", "which accounts did this IP touch"); kept 180
  days; a lost record is acceptable.

Both land in one **audit service** per system, with an internal console for support and an export
for regulators.

What success looks like: a support person signs in to the audit console, searches a prescription
id, sees every change with the before and after values side by side and who made it, clicks
through to the request's trace; exports a patient's access history for a period as CSV; presses
"verify" and is told the trail is intact.

## 2. Goals, non-goals, anti-goals

Goals (decided with Tanvir, 2026-12-04)
- Audit serves support disputes and a regulator.
- Changes are audited with before and after values of the changed fields.
- **Views are audited only for reads a use case marks sensitive.**
- **An audit console plus export** (search, diff, CSV, chain verification).
- **Activity records for investigations only**: route template, user, IP, app version; 180 days;
  an Activity tab.

Non-goals (now)
- Product analytics (later, from metrics or the observability skill).
- Patients reading their own access history (a product feature that can read this store later).
- Auditing every read, list or search.
- Application-level encryption of audit values (storage is encrypted by the platform, §6).
- Replacing the rows' audit columns: they stay (§9, D11).
- The flags server's own `audit_event` (it stays where it is).

Anti-goals (a failure even if it works)
- A committed change of an audited entity without its audit record.
- An audit record that can be edited or deleted by any application user, or a trail whose
  alteration goes unnoticed by verification.
- Secret fields (passwords, tokens, keys) in the audit store.
- Request bodies, query strings or real paths in activity records.
- The audit console or export reachable through the public gateway.
- A request slowed or failed because the activity stream is slow or down.

## 3. Decided with Tanvir (2026-12-04)

| Question | Decision |
|---|---|
| Who uses the audit trail | support (disputes) and a regulator |
| Reads | recorded only for reads a use case marks sensitive |
| How it is read | an internal console plus CSV export |
| Activity records | investigations only (fields and retention as §5.6) |
| Proposals heard, not contested | changed fields only with before/after, secrets never stored; own store with insert-only grants; hash chain; retention configurable, 7 years by default; audit through the outbox; activity lossy |

## 4. Approaches considered

- **A central audit service fed through Kafka — chosen** (P46's lean). One place to search across
  services; tamper evidence and retention in one service; services stay simple (an outbox row).
- B. Each service keeps its own audit table. No new service, but a regulator's question spans
  services, every service needs a console, and grants and verification repeat everywhere.
- C. Audit into the log stack. Logs are sampled, expire, and are not tamper-evident.

## 5. The design

### 5.1 Recording in a service (both stacks)

Kit `core/audit/` (off unless `elioo.audit.enabled=true`; needs messaging):

- An out-port per slice that audits (`PrescriptionAuditPort`), declared in `application/port/out/`
  and implemented in `adapter/out/messaging/` (like the messaging change port) on top of the kit's
  `AuditOutbox`, which writes an **outbox row** (messaging §5.3) to the service's audit topic
  `<service>.audit.v1` in the caller's transaction. The port takes the entity's **audit view**
  records, never maps:
  - `changed(PrescriptionAuditView before, PrescriptionAuditView after, AuditAction action)`:
    `action` is `CREATED`, `UPDATED`, `DELETED` or a domain word; the kit turns each view into
    field values, **drops every component annotated `@AuditSecret`**, and keeps **only the fields
    whose values differ** (all of `after` on create, all of `before` on delete). Because the kit
    reads the annotation itself, a secret field cannot be recorded by mistake.
  - `viewed(PrescriptionAuditView view, String purpose)`: a sensitive read (`purpose` is a fixed
    word per use case, `VIEW_RECORD`, `EXPORT_RECORD`).
- Every audit view names its **data subject**: one component annotated `@AuditSubject` (the
  patient's id for a prescription or an appointment; the entity's own id for a patient). The event
  carries it as `subjectId`, so "everything changed or viewed about this patient" is one search
  across every service. An entity with no personal subject leaves it null.
- **Before values** come from a **locking read**: the base layer gains `findByIdForUpdate` and
  `findOwnedForUpdate` on both stacks (`select … for update`); an audited update reads with it,
  in the same transaction, before writing, so two racing writers cannot both record the same
  "before".
- The audit view is a record mapped from the domain (like the public view in messaging); ids of
  other entities are kept as ids.
- The recorder adds, from the request: the actor (`Caller` subject, or `system` with the job name
  when there is no caller), the actor's roles, `traceId`, `client-request-id`, the service name
  and version, and the time from the `Clock`.
- **Changes**: every use case that writes an audited entity calls `changed(…)` after the
  persistence write, in the same `@Transactional` method (as the messaging change port). A
  rollback removes the audit record with the change.
- **Sensitive reads**: the use case is `@Transactional` (a read that writes one outbox row) and
  calls `viewed(…)` after the read succeeds; a read that fails (404, 403) records nothing (the
  activity record shows the attempt). A sensitive read is normally of one record. A list read
  marked sensitive records **one view per distinct subject in the returned page** (bounded by the
  page-size cap, P39).
- Which entities are audited and which reads are sensitive is the service's decision, listed in
  its README; the template's tests (`auditsChangeInSameTransaction`,
  `auditsSensitiveRead`, `doesNotAuditFailedRead`) are copied per use case.
- Audit topic: a domain-event topic (not compacted), 3 partitions, keyed by `entityType:entityId`
  (one entity's history stays in order), kept 7 days (the audit service is the store; the topic is
  transport).

Audit event value (JSON; CloudEvents headers as messaging §5.1):

```json
{
  "auditId": "0193…", "service": "prescription", "serviceVersion": "1.4.2",
  "entityType": "prescription", "entityId": "3f9c…", "subjectId": "77aa…", "action": "UPDATED",
  "actor": "8d2c…", "actorType": "USER", "actorRoles": ["DOCTOR"],
  "occurredAt": "2026-12-04T09:12:44.120Z", "traceId": "4bf9…", "clientRequestId": null,
  "changes": { "dosage": { "before": "5 mg", "after": "10 mg" } },
  "purpose": null
}
```

### 5.2 The audit service (`skills/elioo-java-style/platform/audit/`)

A finished service like the flags server: servlet stack, its own security, its own Postgres
database (never shared with the system's services), one per system and environment.

- **One replica** (like the flags server); Kubernetes restarts it; Kafka holds the backlog.
- **Consumes** every `*.audit.v1` topic it is given (configuration lists them) and
  `gateway.activity.v1`, through the messaging kit's listener rules (in order per partition;
  transient errors retry in place).
- **Nothing audit is ever dead-lettered.** A record that cannot be read or stored for any reason
  other than a transient error goes to `audit_quarantine` (raw key, value and headers, the source
  topic, partition and offset, the error class, the time) in the audit database, kept as long as
  the audit trail; the console shows the quarantine count and a metric alerts on it. Nothing
  committed is lost to a 14-day dead-letter topic. A poison activity record is dropped and counted.
- **Idempotent**: `audit_dedupe(audit_id primary key, received_at)`, an unpartitioned table, is
  inserted in the same transaction as the audit row; a duplicate fails that insert and the record
  is skipped. Dedupe rows older than 30 days (well past the topic's 7) are pruned by the retention
  job. (A unique index on the partitioned table cannot do this: it must include the partition
  key.)
- **Stores** `audit_event`: `seq`, `audit_id`, `service`, `service_version`, `entity_type`,
  `entity_id`, `action`, `actor`, `actor_type` (`USER`, `SYSTEM`, `AUDITOR`), `actor_roles`,
  `occurred_at`, `received_at`, `trace_id`, `client_request_id`, `changes jsonb`, `purpose`,
  `subject_id`, `stream`, `prev_hash`, `hash`. **Monthly partitions on `occurred_at`** (the
  time the console searches by, so searches prune partitions; retention counts from it too), with
  a default partition for anything outside the created range. Indexes: `(subject_id,
  occurred_at)`, `(entity_type, entity_id, occurred_at)`, `(actor, occurred_at)`, `(trace_id)`.
- **Hash chain** per stream (a stream is one source topic partition, plus one stream for the
  console's own records): `hash = SHA-256(prev_hash ‖ canonical JSON of the row's recorded
  fields)`. The first row of a stream chains to a fixed genesis value. **One writer per stream is
  enforced, not assumed**: `stream_head(stream primary key, last_seq, last_hash)` is updated in the
  same transaction as each insert with `… where stream = ? and last_hash = ?`; if no row matches
  (a consumer that lost its partition kept writing), the transaction rolls back and the record is
  retried by the current owner, so the chain cannot fork. Verification recomputes every stream and
  reports the first broken row.
- **Head digests outside the database.** A chain in the same database as its rows proves nothing
  against someone with owner rights, who could recompute every later hash. So a daily job writes
  every stream's head (`stream`, `last_seq`, `last_hash`, time) as a signed digest file
  (HMAC-SHA-256 with a key from the secret store) to `elioo.audit.digest-destination`: an
  S3-compatible bucket with object lock (write once) when configured, otherwise a directory the
  operator ships elsewhere; the console offers the latest digests for download, and verification
  checks the database against them. `GO-LIVE.md` recommends the object-locked bucket for
  production.
- **Retention**: `elioo.audit.retention` (default 7 years) and `elioo.activity.retention` (default
  180 days). A **separate retention job** (its own Kubernetes CronJob, run mode of the same image,
  with the owner's credentials; the service itself never holds them) creates next months'
  partitions, drops expired ones and prunes `audit_dedupe`. Before an audit partition is dropped,
  each stream's last hash in it is written to `chain_anchor`, so verification starts from the
  anchor and the chain stays checkable after the drop.
- **Database users**: a migration owner (Liquibase and the retention job only). The runtime user
  has `INSERT` and `SELECT` on `audit_event`, `activity_record`, `audit_quarantine`,
  `audit_dedupe` and `chain_anchor`, and `UPDATE` on `stream_head` only; no `DELETE` anywhere.
  Nobody in the application can edit an audit row; an edit with owner rights is caught by
  verification against the external head digests.

### 5.3 The console

Server-rendered pages (Thymeleaf) in the audit service, on the internal network only (its own
internal ingress; never routed by the public gateway).

- **Sign-in**: Spring Security `oauth2Login` against the system's Keycloak realm, client
  `<system>-audit` (confidential), role `auditor` required. Keycloak puts realm roles in the access
  token, not in the ID token or userinfo that `oauth2Login` reads, so the console's client gets a
  realm-roles mapper with "add to ID token" on. The auth design's overlay ensures the client, the
  mapper, its redirect URI and the `auditor` realm role when `overlay.env` sets
  `AUDIT_CONSOLE_CLIENT_ID` and `AUDIT_CONSOLE_BASE_URL`.
- **Audit tab**: search by **subject (the patient)**, by entity (type and id), by actor, by time
  range, by trace id; each row
  shows who, when, action, purpose, and the changed fields as a before/after table; a link to the
  trace (a configured trace-viewer URL with the trace id).
- **Activity tab** (§5.6): search by user, IP, time range; link to the trace.
- **Export**: any search result as CSV (UTF-8, one row per audit event, changes flattened as
  `field: before → after`), streamed, with the query and the export time in a header row.
- **Verify**: runs the chain check (all streams, or one entity's streams) and shows the result; a
  nightly job runs it too and exposes the result as a metric for an alert.
- **The console audits itself**: sign-in, every search, every export and every verification is
  written as an audit row with `actor_type = AUDITOR`, on its own stream.
- **Firebase systems** (no Keycloak): the console is off; a run mode of the service's image
  (`--elioo.audit.export=subject:77aa… --elioo.audit.from=… --elioo.audit.to=…`, and
  `--elioo.audit.verify`), run as a one-off job with database access, writes the CSV and the verify
  report and exits (production images carry no Gradle). The export and verify runs are audited.

### 5.4 Data protection

- Audit values can be health data: the audit database is the system's most sensitive store. Its
  volume is encrypted by the platform (storage class or disk encryption, a `GO-LIVE.md` check);
  connections use TLS; only the audit service's users can reach it.
- `@AuditSecret` fields never leave the service. Free-text fields may be audited (a dispute may
  turn on them); the service decides per field.
- Erasure: the audit trail is kept for its retention even when the subject's data is erased
  elsewhere (a regulator's record); the README says so and names the retention setting as the
  place a jurisdiction's rule is applied.

### 5.5 Kafka

- Each service's Strimzi user gains write on its own `<service>.audit.v1`; the audit service's
  user reads every audit topic and `gateway.activity.v1` and its own group (it writes no
  dead-letter topics: audit goes to quarantine, activity poison is dropped); the gateway's user
  writes `gateway.activity.v1`. Topic files follow the messaging design's conventions.

### 5.6 Activity records

- **The gateway emits** one record per request after the response completes: `time`, `userId`
  (null for public routes), `method`, `route` (the path **with every id segment masked**: a UUID
  or all-digit segment becomes `{id}`, so `/api/v2/appointment/patient/bookings/3f9c…` is recorded
  as `/api/v2/appointment/patient/bookings/{id}`; the skill's paths carry ids only as such
  segments, and identity comes from the token, §6),
  `status`, `durationMs`, `traceId`, `clientIp`, `appVersion` and `platform` (parsed from the
  user agent: name and version only), `gatewayInstance`. No bodies, no query strings, no headers.
- It hands each record to **its own bounded in-memory queue** (10 000 records); a non-blocking
  offer that fails (queue full) drops the record and counts it (`activity.dropped`). One
  dedicated sender thread drains the queue into a Kafka producer (`acks=1`, batching,
  `max.block.ms` 1 s, `buffer.memory` sized for the queue); a send that fails or times out is
  dropped and counted. No Kafka call ever runs on a Netty event-loop thread, and Kafka's own
  blocking behaviour never reaches a request. The topic is kept 3 days,
  6 partitions, keyed by `userId` (or the IP when there is none).
- The gateway design gains this as §5.8a; the gateway's Kafka user and the producer settings go
  with it.
- **The audit service stores** them in `activity_record` (monthly partitions, 180 days, batched
  inserts, no chain; duplicates tolerated).

### 5.7 Delivery and tests

- `platform/audit/` with README and `GO-LIVE.md`; `scripts/build-audit.sh` with `--up` (the demo
  topology plus the audit service).
- Kit `core/audit/` on both stacks, a template slice example, the guide's new **§17 Audit and
  activity** (what to audit, sensitive reads, the tests to copy), `RULES.md` lines (every write of
  an audited entity records its change in the same transaction; a sensitive read records a view;
  `@AuditSecret` fields never recorded), `decisions.md` P46 accepted with this spec.
- The demos: `appointment` audits appointments (changes, subject = the patient) and marks a
  doctor's read of one appointment by id (the existing endpoint) as a sensitive read; the smoke checks the console's search, the diff, the
  CSV, verification, and an activity row for a request.
- Tests: the audit outbox row commits and rolls back with the change; only changed fields;
  `@AuditSecret` absent even when the view's field changed; `subjectId` set; the locking read
  records the right "before" for two racing writers; a list read records one view per subject;
  a poison audit record lands in quarantine, never a dead-letter topic; a second writer on a
  stream is refused by `stream_head`; head digests are written and verification fails against a
  tampered row; failed read records nothing; duplicate delivery stored once; the chain
  verifies, and an edit made as the owner is reported at the right row; verification survives a
  dropped partition through its anchor; the runtime user cannot `UPDATE` or `DELETE`; the console
  refuses a user without `auditor`; searches and exports are themselves audited; CSV escaping;
  activity: Kafka down never slows a request (drops counted), the route template not the path,
  no query string; retention drops expired partitions.

## 6. Failure modes

| Failure | What happens |
|---|---|
| Kafka down | services' audit rows wait in their outboxes (nothing lost); activity records are dropped and counted |
| Audit service down | audit and activity wait in Kafka (7 and 3 days); consumed on return |
| Audit database down | consumers pause (in place, nothing dead-lettered); the console answers 503 |
| A poison audit record | quarantined in the audit database (kept with the trail), alert; the stream continues |
| A row edited by a database owner | verification against the external head digests reports the stream and the row |
| A stale consumer keeps writing after a rebalance | its insert fails the `stream_head` check and rolls back; the chain does not fork |
| Audit service away longer than 3 days | activity records of that gap are lost (acceptable); audit is kept 7 days on the topic |

## 7. Left to the builder

- Canonical JSON rules for hashing (key order, number and time formats), fixed by a test vector.
- The console's page layout (plain, server-rendered; the flags console's look is a fine match).
- Partition management details (own job; no extension required).
- User-agent parsing (a small parser for the app's own user-agent format plus browser families).

## 8. My calls (for Tanvir to check)

1. **One audit service per system**, servlet, own database, like the flags server.
2. **Audit goes service → outbox → Kafka → audit service**; activity goes gateway → Kafka → audit
   service, lossy.
3. **The kit computes the diff from audit-view records**; only changed fields travel;
   `@AuditSecret` components are dropped by the kit itself.
4. **Sensitive reads become small write transactions** (one outbox row); failed reads record
   nothing.
5. **A hash chain per Kafka partition stream**, one writer enforced by `stream_head`, anchors kept
   when partitions are dropped.
6. **Insert-and-select-only database user** (plus `UPDATE` on `stream_head`); retention runs as a
   separate job with owner rights.
7. **The console signs in with Keycloak (`auditor` role)**; the overlay gets an `--audit-console`
   option; Firebase systems get the command-line export only.
8. **The console audits its own use** (sign-ins, searches, exports, verifications).
9. **Activity: route templates, never real paths**; a 10 000-record buffer, drops counted; 3-day
   topic, 180-day table.
10. **Audit kept 7 years by default**, configurable per environment; erasure elsewhere does not
    remove audit rows.
11. **Platform storage encryption, not application-level encryption**, for the audit database.
12. **Audit topics 3 partitions keyed by entity**, kept 7 days as transport only.
13. **Every audit event names its data subject** (`@AuditSubject`), so a patient's whole history
    is one search across services; a sensitive list read records one view per subject.
14. **Signed daily head digests outside the database** (an object-locked bucket when configured),
    because a chain in the same database cannot prove anything against its owner.
15. **Activity masks id segments in the real path** instead of a route template the gateway does
    not have.
16. **A locking read (`for update`) before audited updates**, added to the base layer on both
    stacks, so "before" is right under concurrent writes.
17. **Audit records are quarantined, never dead-lettered**; a duplicate is caught by an
    unpartitioned dedupe table.
18. **The audit service runs one replica.**
19. **Partitions on `occurred_at`**, the time searches and retention use.

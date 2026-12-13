## 17. Audit and activity

A system keeps two records beside its data, for two readers. The **audit trail** answers support
when a dispute turns on "who changed this prescription, when, and what was it before?", and a
regulator who asks "who changed or viewed this patient's data, over this period, and was the record
left alone?". It is reliable, kept for years and tamper-evident. **Activity records** answer an
investigation: "what did this account do in the hour before the complaint", "which accounts did
this address touch". The gateway emits one per request; they are kept 180 days and a lost one is
acceptable. Row audit columns (§9) stay as they are: they show the last change only, no reads, and
they are edited with the row. (accepted: P46)

Both streams reach one **audit service** per system (`platform/audit/`). A service only records: it
writes its audit events through the outbox, in the transaction of the change they describe, and
never talks to the audit service. The pieces are opt-in. A service that audits copies the messaging
layer, which holds them (`kit/common/messaging/`, `kit/<stack>/messaging/`, the `core/audit` classes
in both), and the slice's `templates/{common,<stack>}/audit/` files (`kit/README.md`,
`templates/README.md`). The template slice is **not** audited by default: `scripts/build-sample.sh
--audit` renders the audited variant, and `tests/sample/audit/apply.sh` shows the edits a slice makes
to its own files.

### What to audit

- **Audit** an entity whose changes can settle a dispute or touch a patient: a prescription, an
  appointment, a patient's record, a payment, an account's roles. The service lists them in its
  README.
- **Do not audit** every read, or what analytics wants (page views, searches, counts): activity
  records and metrics are for those. The one reads that are audited are the ones a use case marks
  sensitive (Sensitive reads).
- Each entity's audited writes are every create, update and delete of it, by any caller or job.

### The audit view

The trail records a **view**, never the entity: a record in `application/port/out/dto/`, named
`<Feature>AuditView`, with one component per field the trail may show.

- **`@AuditSubject`** marks the one `UUID` component naming the data subject (the patient's id on an
  appointment; the entity's own id on a patient). The event carries it as `subjectId`, so everything
  about one person is one search across services. A view with no person as subject has none.
- **`@AuditSecret`** marks a component that is never recorded: a password hash, a token, a key. It
  is dropped from every event, changed or not (`AuditDiffTest`). A secret is never audited, even
  masked.
- **Free text** (a note, a reason) is audited only by decision: a dispute may turn on it, so the
  service decides per field and writes the decision in its README. A free-text field is not
  `@AuditSecret` by default, and not in the view by accident.
- The view is mapped from the domain object by a MapStruct mapper next to the use case's other
  mappers; an unmapped component fails the compile. It holds no more than the trail needs.

An event is `auditId`, `service`, `serviceVersion`, `entityType`, `entityId`, `subjectId`, `action`,
`actor`, `actorType`, `actorRoles`, `occurredAt`, `traceId`, `clientRequestId`, `changes` and
`purpose`. `changes` is `{field: {before, after}}` and holds only the fields that differ: all of
`after` on a create, all of `before` on a delete. The action is `CREATED`, `UPDATED`, `DELETED`,
`VIEWED` or a domain word; a purpose or domain word matches `[A-Z][A-Z_]{0,39}`.

### Port and adapter

The slice declares `<Feature>AuditPort` in `application/port/out`, with `changed(before, after,
action)` and `viewed(view, purpose)`, and implements it in `adapter/out/messaging/<Feature>AuditAdapter`
with the kit's `AuditOutbox`. **Only the outbound messaging adapters use `AuditOutbox`**
(`audit_outbox_only_in_messaging_adapters`). `AuditOutbox` calls `OutboxWriter.writeEvents`, so an
audit event is one `outbox_event` row; the relay sends it (§16). It takes the actor from the
request's `Caller` (`actorType` `USER`, its roles), the trace id from the current span, the time
from the `Clock` bean and the `auditId` from `Ids.newId()`. Called without a transaction it refuses
(`IllegalStateException`) and writes nothing (`AuditOutboxIntegrationTest`).

The adapter logs a failed write once, by audit id and entity id, never a value, and throws
`AppException(DATABASE_ERROR)` with the cause attached, so the use case's transaction rolls back
with it: **a change that cannot be audited does not commit.**

### Recording a change

The use case calls the port **after** the persistence write, in the same `@Transactional` method
(and after the change port's call when the slice also publishes, §16). The change, its event and its
trail commit or roll back together; the kit proves that a rollback removes the audit row
(`AuditOutboxIntegrationTest`).

- A create calls `changed(null, view(saved), AuditAction.CREATED)`, a delete `changed(view(before),
  null, AuditAction.DELETED)`.
- **An audited update reads its row with the locking read first**: `findByIdForUpdate(id)` or
  `findOwnedForUpdate(id, ownerId)` (§9). Without the lock, a second writer's update can commit
  between the read and the write, and the trail would record a "before" that was never current. The
  call is `changed(view(before), view(after), AuditAction.UPDATED)`.
- In a use case that is also idempotency-marked the order is claim, locking read, persistence write,
  change port, audit port, `complete(…)` (§6, §9).

Every audited use case has the test `auditsChangeInSameTransaction` (the outbox holds the event, with
the changed fields and the actor, and a refused create leaves no event): the template's
`<Feature>AuditTrailIntegrationTest`.

### Sensitive reads

A use case marks a read **sensitive** when seeing the record is itself something a regulator asks
about (a patient's chart, an export). It is `@Transactional` and calls `viewed(view, "VIEW_RECORD")`
(or `"EXPORT_RECORD"` for an export) **after** the record was found.

- One record: one `VIEWED` event, with the purpose.
- A list marked sensitive: one event per distinct subject on the page (`viewedPage`), `entityId`
  null, never one per row.
- **A failed read records nothing**: a not-found, another owner's id (a 404, §6) or an error writes
  no event. A read is recorded after it succeeded, never before (`auditsSensitiveRead`,
  `doesNotAuditFailedRead`).
- A read that is not sensitive records nothing; it is not audited "just in case".

### System jobs

A scheduled job or a listener has no `Caller`. Its writes are recorded as `system:<job>` (`actorType`
`SYSTEM`, no roles). Wrap the work in `AuditJob` to name the job; without it the name is
`spring.application.name`. A job never borrows a user's identity.

### Switching it on

`elioo.audit.enabled` is `false` in the kit. A service that audits sets `elioo.audit.enabled=true`
in **its own copy of `messaging.properties`**, committed with its code: `application.properties`
imports `messaging.properties`, and an imported file outranks the one that imports it, so a line in
`application.properties` would lose to the kit's `false`. It is a code decision, never an
environment switch (`AUDIT_ENABLED` does not exist). `true` without `elioo.messaging.enabled=true`
refuses start-up (`AuditStartupCheck`): a service that audits cannot run with Kafka off, because an
event that cannot be sent is a record that never arrives.

### The topic

Each service has one audit topic, `<service>.audit.v1` (`<service>` is `spring.application.name`): a
domain-event topic (§16), `cleanup.policy=delete`, 3 partitions, kept 7 days, keyed
`entityType:entityId`, so one entity's events keep their order. The value is the event above; the
headers are CloudEvents (§16) with `ce_id` the `auditId`, `ce_type` `<service>.audit` and `ce_source`
`/<service>`. A service never creates it: the system's `strimzi/topics/<service>.audit.v1.yaml` does,
and the service's Strimzi user gains write on that topic (`platform/kafka/`). The audit service's user
reads every audit topic. Audit values are never in logs, headers or keys other than the entity key;
logs carry the audit id and entity id only (§7). The topic vouches for the service: the audit service
quarantines an event whose `service` is not its topic's `<service>`, so an overridden `elioo.audit.topic`
is refused there.

### With tenancy

A service that serves tenants (§18, accepted: P51) records each event in its tenant:

- The event carries `tenantId`, the slug of the tenant whose transaction wrote it (null without
  tenancy). The record has the `tenant-id` header and the key `<slug>:<entityType>:<entityId>`, so one
  tenant's history of an entity stays on one partition. The outbox row's `tenant_id` is filled by the
  transaction (§9). A consumer takes the tenant from the header or the payload.
- **Chains are per (tenant, service).** The audit service chains a record with `tenant-id` in a stream
  of its own, `<slug>/<topic>:<partition>`; a record without `tenant-id` keeps today's stream (the topic
  partition). A tenant's streams are deleted whole when its audit retention ends (at removal with `with-data`, or after
  the period from `removedAt`; until then only `platform-auditor` reads them), which breaks no other chain.
  A record whose `tenant-id` header is invalid is quarantined.
- **A removal is recorded**: in `audit.tenant_removal`, with each removed stream's last sequence and
  head hash, and as a `TENANT_STREAMS_REMOVED` row in the `console` stream that the removal function
  writes in its own transaction, whoever calls it. Verify names each removed stream as removed by that
  command, never as intact.
- **Roles.** The console's `auditor` role is per tenant: it searches within its own tenant.
  `platform-auditor` spans tenants, for operations. The console's own row about a tenant (a sign-in,
  search, export, verify or refusal of its users, and a `platform-auditor` read of it) is in that
  tenant's `<slug>/console` stream, so it is read in the tenant's scope and leaves with the tenant.
- **Activity records** carry the tenant, set at the gateway; services still emit none.

### Activity records

The gateway emits one record per request after the response completes: the time, `userId` (null on a
public route), method, the route with every id segment masked (`{id}`), status, duration, trace id,
client address, app version and platform. No bodies, query strings or headers. **Services do
nothing**: they emit no activity record and read none. A record is handed to a bounded queue; a full
queue or a failed send drops the record and counts it, and a request never waits on Kafka.

### The audit service

`platform/audit/` is a finished service, like the flags server: servlet stack, one replica, its own
Postgres database that no other service shares, on the internal network only and never routed by the
gateway. It consumes every `*.audit.v1` topic it is given and `gateway.activity.v1`.

- **Stores** each audit event in `audit_event` (monthly partitions on `occurred_at`) and chains the
  rows of one stream (a topic partition, plus `console` for its own rows, and `<slug>/console` for a
  tenant's) by `hash = SHA-256(prev_hash ‖ canonical JSON)`. A record that cannot be stored for a reason other than a transient one goes to
  `audit_quarantine`, never to a dead-letter topic, except a record of a removed tenant, which is
  dropped and counted (`audit.removed-tenant.dropped`); a poison activity record is dropped and counted.
  The runtime database user cannot update or delete an audit row. With tenancy on it can remove one
  tenant's rows whole, through the removal function only (granted at migrate only with tenancy on), and
  that removal is recorded as above.
- **Digests**: a daily HMAC-signed digest of every stream's head goes outside the database (an
  object-locked bucket, or a directory the operator ships), so an edit with owner rights is caught.
- **Console** for support and regulator, signed in through the realm's `auditor` role: search by
  entity, subject, actor or trace, with before and after side by side; export to CSV; verify the
  chain. Signing in, searching, exporting and verifying are themselves audited, before the result is
  returned, and so is a refused read (another tenant's rows, a platform page).
- **Retention**: `elioo.audit.retention` (default 7 years), `elioo.activity.retention` (180 days),
  both periods (`7y`, `180d`; months are `m`) with a floor and a ceiling (a year to 100 years, 31 days
  to 2 years) outside which the service refuses to start, done only by the retention run mode with the
  owner's credentials, which records each
  run, with the partitions it dropped, as a `RETENTION` row in the `console` stream.
- **Erasure does not remove audit rows.** The trail is kept for its retention even when the
  subject's data is erased elsewhere; it is a regulator's record. `elioo.audit.retention` is where a
  jurisdiction's rule is applied.

### Tests to copy

`templates/README.md`, "Audit", lists the files and the tests: the template's
`<Feature>AuditTrailIntegrationTest` (`auditsChangeInSameTransaction`, `auditsSensitiveRead`,
`doesNotAuditFailedRead`), and the service test's `createAuditsCreatedAfterSave`,
`refusedCreateAuditsNothing`, `getOwnAuditsView` and `getOwnOfAnotherOwnerAuditsNothing`. The kit
brings its own: `AuditDiffTest`, `AuditEventFactoryTest`, `AuditOutboxIntegrationTest`,
`AuditStartupCheckTest` and the event's contract test. A service that audits runs every integration
context with `elioo.messaging.enabled=true` and the relay off, because it refuses to start without
messaging.

### Reactive

The port returns `Mono<Void>`, and so do the adapter and `AuditOutbox`. The use case puts the audit
call into the chain after the persistence write, inside the same transactional boundary, and gives
the saved object back with `then(...)`: `.flatMap(saved -> auditPort.changed(null, view(saved),
AuditAction.CREATED).thenReturn(saved))`. A `Mono<Void>` that is built and never subscribed records
nothing, so the audit call is part of the returned chain, never a statement beside it. The actor is
read from the security context in the Reactor context; a job names itself with
`.contextWrite(AuditJob.named("nightly-close"))`. A sensitive read adds its `viewed(…)` the same way,
after the find. Outside a transaction the `Mono` fails with `IllegalStateException`.

### Servlet

The port is blocking and returns `void`; the use case calls it after the persistence write in the
`@Transactional` method. The actor is the `Caller` of the request's thread (or the job's name from
`AuditJob.run(job, work)`), and `AuditOutbox` joins the method's transaction through
`OutboxWriter`'s `JdbcClient` insert.

### Rules

- **Enforced (kit)** Every write of an audited entity calls its audit port after the persistence write in the same transaction; `AuditOutbox` refuses outside a transaction (`AuditOutboxIntegrationTest`). (accepted: P46)
- **Enforced (kit)** `@AuditSecret` components are never recorded, changed or not (`AuditDiffTest`). (accepted: P46)
- **Enforced** Only `adapter/out/messaging/` uses `AuditOutbox` (`audit_outbox_only_in_messaging_adapters`). (accepted: P46)
- **Convention** A sensitive read records a view after it succeeded, never before; a failed read records nothing. (accepted: P46)
- **Convention** An audited update reads its row with `findByIdForUpdate` or `findOwnedForUpdate` first. (accepted: P46)
- **Convention** Every audit view names its data subject with one `@AuditSubject` (a `UUID`), or none when no person is the subject. (accepted: P46)
- **Convention** Each audited use case copies `auditsChangeInSameTransaction`, `auditsSensitiveRead` or `doesNotAuditFailedRead`. (accepted: P46)
- **Convention** Audit values are never logged; logs carry the audit id and entity id only. (accepted: P46)
- **Enforced** In the audit service only two paths remove audit rows, and each leaves a row in the `console` stream: the retention run mode, as the database owner, drops expired partitions and writes a `RETENTION` row; with tenancy on, the removal function removes one tenant's streams whole and writes a `TENANT_STREAMS_REMOVED` row in the caller's transaction, whoever calls it. The runtime user cannot update or delete a row and holds the function only with tenancy on; verify names a removed stream as removed by its command, never intact (`GrantsIntegrationTest`, `TenantRemovalIntegrationTest`, `RetentionIntegrationTest`). (accepted: P46, P51)
- **Convention** With tenancy an audit event carries its tenant (`tenantId`, the `tenant-id` header, the key `<slug>:<entityType>:<entityId>`), and the audit service chains it per (tenant, service) in the stream `<slug>/<topic>:<partition>`. (accepted: P51)

# Audit trail and activity records (P46) implementation plan

> **Controller ruling (2026-12-04, before execution):** the template slice is **not** audited by
> default. Messaging and audit are off by default (messaging spec §5.6, audit spec §5.1), so a new
> service must not need Kafka to build. The audited example lives in the template as an opt-in
> variant (rendered only when the sample build enables audit, e.g. a `--with-audit` flag of
> `build-sample.sh`, or commented code with its tests under the same switch), and the demos carry
> the real audited slice. Where a task below says the template is audited by default, apply this
> ruling instead.


> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Every elioo service on either stack records each change of an audited entity (before and
after of the changed fields, the data subject, the actor) and each sensitive read through its
outbox; one audit service per system stores them with activity records from the gateway,
tamper-evident and kept for years, and serves them to support and a regulator through an internal
console, a CSV export and a verify button.

**Architecture:**
- **Kit `core/audit/` (both stacks):** the stack-neutral model in `kit/common` (annotations, the
  diff, the event and its factory); per stack an `AuditOutbox` that writes the event as one
  messaging outbox row in the caller's transaction. A slice audits through its own out-port
  (`<Feature>AuditPort`) implemented in `adapter/out/messaging/`.
- **`platform/audit/`:** a finished servlet service with its own Postgres: Kafka consumers for
  `*.audit.v1` and `gateway.activity.v1`, quarantine instead of dead letters, a per-stream hash
  chain guarded by `stream_head`, signed head digests stored outside the database, monthly
  partitions on `occurred_at` maintained by a separate retention run mode, and a Thymeleaf console
  behind Keycloak `oauth2Login` (role `auditor`) that audits its own use. Firebase systems use run
  modes (export, verify) instead of the console.
- **Around it:** the Keycloak overlay ensures the console's client, Strimzi topic and user files
  for the audit topics, the demos audit appointments, `scripts/build-audit.sh --up` proves it end
  to end.

**Tech Stack:** Java 25, Spring Boot 4.1.3 (Spring MVC on virtual threads, Spring WebFlux, Spring
Data JDBC, `JdbcClient`, R2DBC), Spring Kafka (Boot-managed), Spring Security OAuth2 Client,
Thymeleaf, Liquibase, PostgreSQL 17, Jackson 3, AWS SDK v2 `s3` (pin the latest release when Task 9
starts; 2.59.16 on 2026-12-04), Testcontainers 2.0.5 (Postgres, Kafka, MinIO), Gradle 9.9.2.

**Spec:** `docs/superpowers/specs/2026-12-04-audit-activity-design.md`, approved 2026-12-04. Read
all of it first; "spec §N" refers to it, and a bare §N means `skills/elioo-java-style/guide/NN-*.md`.
Also read, for the interfaces this plan consumes:
`docs/superpowers/specs/2026-12-04-messaging-design.md` (§5.1, §5.3, §5.4, §5.6, §5.7),
`docs/superpowers/specs/2026-12-03-auth-design.md` (§5.3, §5.5, §5.6) and
`docs/superpowers/specs/2026-12-03-ff4j-server-design.md` (§5.1, §5.6, §6: the service shape this
one follows).

## Global Constraints

**Order and scope**
- Runs after: kit foundations; the telemetry kit (P42, P43); messaging (P50: `core/messaging/`,
  outbox, relay, listener rules, `platform/kafka/`); the Keycloak overlay (`platform/keycloak/`).
  The gateway plan is **not** a prerequisite.
- Already done elsewhere, not rebuilt here: the base layer's locking reads `findByIdForUpdate` and
  `findOwnedForUpdate`; the gateway's activity emitter (spec §5.6 first three bullets) and the
  gateway's Kafka user.
- Before Task 1, `bash scripts/check-skill.sh all` and `bash scripts/build-sample.sh` (both stacks)
  are green on the branch, and `check-skill.sh names` accepts the word Keycloak under `platform/`
  (the overlay plan made it so). If any is red, stop and report; do not fix another plan's work.

**Recording (kit)**
- `elioo.audit.enabled` is a plain property, `false` in the kit, set to `true` in the
  `application.properties` of a service that audits (a code decision, never an environment
  switch). `true` without `elioo.messaging.enabled=true` refuses startup.
- Topic `<service>.audit.v1` (`<service>` = `spring.application.name`); domain-event topic
  (`cleanup.policy=delete`), 3 partitions, keyed `entityType:entityId`, kept 7 days.
- Event value: exactly the spec §5.1 JSON fields: `auditId`, `service`, `serviceVersion`,
  `entityType`, `entityId`, `subjectId`, `action`, `actor`, `actorType`, `actorRoles`,
  `occurredAt`, `traceId`, `clientRequestId`, `changes` (`{field: {before, after}}`), `purpose`.
  CloudEvents headers per messaging §5.1 with `ce_id` = `auditId`, `ce_type` = `<service>.audit`,
  `ce_source` = `/<service>`.
- `changed(before, after, action)` keeps only differing fields (all of `after` on create, all of
  `before` on delete) and drops every `@AuditSecret` component; `viewed(view, purpose)` records
  action `VIEWED`. Actions `CREATED`, `UPDATED`, `DELETED`, `VIEWED` or a domain word; purposes and
  domain words match `[A-Z][A-Z_]{0,39}`.
- Actor: the `Caller` (`actorType` `USER`, its roles), else `system:<job>` (`SYSTEM`, no roles),
  `<job>` from an `AuditJob` scope or `spring.application.name`. Time from the `Clock` bean;
  `auditId` from `Ids.newId()` (UUIDv7).
- An audit write happens after the persistence write, in the same `@Transactional` method; a write
  outside a transaction is refused (`IllegalStateException`).
- An audited update reads the row with the base layer's locking read first.
- A sensitive read records only after it succeeded; a list marked sensitive records one view per
  distinct subject in the page (`entityId` null).

**Audit service**
- Servlet, one replica (`Recreate` strategy), own Postgres, never shared; internal network only;
  never routed by the gateway.
- Nothing audit is dead-lettered: non-transient failures go to `audit_quarantine` (raw key, value,
  headers, topic, partition, offset, error class, time; never the exception message). A poison
  activity record is dropped and counted.
- Stream = `<topic>:<partition>`, plus `console` for the console's and the run modes' own rows.
  `hash = hex(SHA-256(prev_hash ‖ canonical JSON))`; genesis `prev_hash` = 64 × `0`.
- `stream_head` update `… where stream = ? and last_hash = ?`; no row matched → roll back and retry.
- Digests: HMAC-SHA-256 with `AUDIT_DIGEST_KEY`, daily, to `elioo.audit.digest-destination`
  (`s3://bucket/prefix` with object lock, or `file:/dir`).
- Retention: `elioo.audit.retention` default `7y`, `elioo.activity.retention` default `180d`,
  `audit_dedupe` pruned after `30d`; done only by the retention run mode with the owner's
  credentials.
- Database users: owner (migrate and retention run modes only); runtime: `INSERT, SELECT` on
  `audit_event`, `activity_record`, `audit_quarantine`, `audit_dedupe`, `chain_anchor`;
  `SELECT, INSERT, UPDATE` on `stream_head`; no `DELETE`, `UPDATE` elsewhere, `TRUNCATE` anywhere.
- Console: `oauth2Login`, registration id `keycloak`, client `<system>-audit` (confidential),
  realm role `auditor` required, realm roles read from the ID token (`realm_access.roles`); sign-in,
  refused sign-in, search, export, verify and digest download are audited (`actor_type`
  `AUDITOR`) before the result is returned; if that write fails, the action fails.
- CSV: UTF-8, first row `# query: <params>; exported at <ISO-8601 UTC>`, then the column row, then
  one row per event; `changes` flattened `field: before → after` joined by `; `; RFC 4180
  quoting; streamed.

**Repository rules**
- All fixed skill decisions hold: §4/§5 layering, §6 security, §7 logging (ids only, never audit
  values in logs), §8 envelope, §9 pool rule, rule tags, D20.
- No employer, company, client or office product name in any file. `scripts/check-skill.sh names`
  stays green.
- Verification: `bash scripts/check-skill.sh all`; `bash scripts/build-sample.sh` with `--stack
  reactive|servlet` and its modes (`--kit-only`, `--functional`, `--violation <rule>`, `--up`);
  `bash scripts/build-audit.sh` (Task 5 creates it). Report test counts; none may drop.
- Never open anything under `tests/behaviour/`.
- Work on branch `feat/audit-activity`; no push. Every commit message ends with the line
  `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

## Review Focus

1. **A changed value beginning with `=`, `+`, `-` or `@`** (a free-text reason like
   `=HYPERLINK(…)`) exported to CSV and opened in a spreadsheet: the cell is neutralised with a
   leading `'`, never evaluated (Task 12, `csvNeutralisesFormulaCells`).
2. **An activity record whose `route` still carries a query string or a raw UUID or number
   segment** (an older or buggy gateway): stored with the query dropped and id segments masked as
   `{id}`, counted in `activity.sanitised`, never stored raw (Task 8,
   `sanitisesRouteFromOlderEmitter`).
3. **A service clock with nanosecond precision**: `timestamptz` keeps microseconds, so a hash over
   the raw value would never verify after a round trip; times are truncated to microseconds before
   hashing and storing (Task 6, `nanosecondTimeVerifiesAfterRoundTrip`).
4. **One stream's rows straddling a month** (an outbox row delayed past midnight lands with an older
   `occurred_at` after newer ones), then the older month is dropped: verification still reports the
   chain intact through anchors (Task 10, `interleavedMonthsVerifyAfterDrop`).
5. **A service publishing an event that claims `actorType` `AUDITOR`**, or whose JSON repeats a
   key: quarantined, never stored as if the console wrote it (Task 7, `serviceCannotClaimAuditor`,
   `duplicateKeyIsQuarantined`).

---

### Task 1: P46 accepted and the stack-neutral audit model (kit/common)

**Files:**
- Modify: `skills/elioo-java-style/decisions.md`. P46: `Status: accepted`, `Decided: 2026-12-04`,
  `Change:` rewritten as a summary of spec §5 (two streams; kit `core/audit` through the outbox;
  audit service with chain, digests, quarantine, partitions, retention job, console; activity from
  the gateway), `Guide section: 4, 9, 17`, `Spec: docs/superpowers/specs/2026-12-04-audit-activity-design.md`.
  `## Next id` unchanged.
- Create in `kit/common/src/main/java/{{rootPath}}/core/audit/`: `AuditSecret.java`,
  `AuditSubject.java`, `AuditAction.java`, `AuditActorType.java`, `AuditActor.java`,
  `AuditTrace.java`, `FieldChange.java`, `AuditDiff.java`, `AuditEvent.java`,
  `AuditEventFactory.java`, `AuditProperties.java`.
- Tests in `kit/common/src/test/java/{{rootPath}}/core/audit/`: `AuditDiffTest.java`,
  `AuditActionTest.java`, `AuditEventFactoryTest.java`, `AuditEventContractTest.java`; fixture
  `kit/common/src/test/resources/audit/audit-event-v1.json` (the spec §5.1 example with real
  UUIDs).

**Interfaces:**
- Consumes: `Caller` (`core/security`), `Ids.newId()`, Jackson 3 `tools.jackson.databind.json.JsonMapper`.
- Produces:

```java
@Target(ElementType.RECORD_COMPONENT) @Retention(RUNTIME) public @interface AuditSecret {}
@Target(ElementType.RECORD_COMPONENT) @Retention(RUNTIME) public @interface AuditSubject {} // on a UUID component only
public record AuditAction(String name) {               // name matches [A-Z][A-Z_]{0,39}
    public static final AuditAction CREATED, UPDATED, DELETED, VIEWED;
    public static AuditAction of(String domainWord);
}
public enum AuditActorType { USER, SYSTEM, AUDITOR }
public record AuditActor(String id, AuditActorType type, List<String> roles) {
    public static AuditActor of(Caller caller);         // roles sorted
    public static AuditActor system(String job);        // id "system:" + job, no roles
}
public record AuditTrace(String traceId, String clientRequestId) {}  // either may be null
public record FieldChange(JsonNode before, JsonNode after) {}
public final class AuditDiff {
    public static Map<String, FieldChange> changes(Record before, Record after, JsonMapper mapper); // LinkedHashMap in component order
    public static UUID subjectOf(Record view);          // null when no @AuditSubject
}
public record AuditEvent(UUID auditId, String service, String serviceVersion, String entityType, UUID entityId,
        UUID subjectId, String action, String actor, AuditActorType actorType, List<String> actorRoles,
        Instant occurredAt, String traceId, String clientRequestId, Map<String, FieldChange> changes, String purpose) {
    public String key();   // entityType + ":" + entityId; a page view (entityId null) keys by entityType + ":" + subjectId
}
public final class AuditEventFactory {
    public AuditEventFactory(Clock clock, JsonMapper mapper, String service, String serviceVersion);
    public AuditEvent changed(String entityType, UUID entityId, Record before, Record after, AuditAction action, AuditActor actor, AuditTrace trace);
    public AuditEvent viewed(String entityType, UUID entityId, Record view, String purpose, AuditActor actor, AuditTrace trace);
    public List<AuditEvent> viewedPage(String entityType, List<? extends Record> views, String purpose, AuditActor actor, AuditTrace trace);
}
@ConfigurationProperties("elioo.audit") @Validated
public record AuditProperties(boolean enabled, @NotBlank String topic, @NotBlank String serviceVersion) {}
```

Rules the code holds:
- `entityType` matches `[a-z][a-z0-9-]{0,39}`; `before` and `after` both null, or of different
  record classes, is `IllegalArgumentException`.
- A view with more than one `@AuditSubject`, or one on a non-`UUID` component, is
  `IllegalArgumentException` naming the record class (never a value).
- Values become JSON through the given `JsonMapper` (`UUID` and `Instant` as strings, enums by
  name); equality is compared on the JSON trees.
- `occurredAt` is `Instant.now(clock)` truncated to microseconds.
- `viewedPage` builds one event per distinct subject (null subjects grouped as one), with
  `entityId` null and `changes` null.

- [ ] **Step 1: Write the failing tests** (`@Nested` by behaviour, `@DisplayName` as in §11):
  - `AuditDiffTest`:
    - `keepsOnlyChangedFields`: `before` status `REQUESTED`, `after` `CONFIRMED`, the other
      fields equal → `changes` has exactly `status` with `before` `"REQUESTED"`, `after`
      `"CONFIRMED"`.
    - `createRecordsAllOfAfter`: `before` null → every non-secret component, `before` JSON null.
    - `deleteRecordsAllOfBefore`: `after` null.
    - `secretNeverRecordedEvenWhenChanged`: an `@AuditSecret String pin` that differs → no `pin`
      key on update, create and delete.
    - `subjectFromAnnotatedComponent`: returns the patient id; `noSubjectIsNull`.
    - `twoSubjectsRefused`, `subjectOnStringRefused`, `differentRecordTypesRefused`.
    - `valuesAsJson`: a `BigDecimal 5.50`, an `Instant`, a `UUID`, an enum come out as the
      mapper writes them.
  - `AuditActionTest`: `CREATED.name()` is `"CREATED"`; `of("RESCHEDULED")` ok; `of("rescheduled")`,
    `of("")`, a 41-character word → `IllegalArgumentException`.
  - `AuditEventFactoryTest`:
    - `changedFillsEveryField`: fixed `Clock` at `2026-12-04T09:12:44.120000789Z` →
      `occurredAt` `2026-12-04T09:12:44.120000Z`; `auditId` version 7; service and version
      from the constructor; actor from `AuditActor.of(new Caller("u1", Set.of("DOCTOR")))`.
    - `viewedHasActionViewedAndPurpose`: `action` `"VIEWED"`, `purpose` `"VIEW_RECORD"`, `changes`
      null; a purpose `"view"` → `IllegalArgumentException`.
    - `pageRecordsOneViewPerSubject`: 5 views of 2 patients → 2 events, `entityId` null, subjects
      the two patient ids.
    - `keyIsTypeColonId`: `"appointment:" + id`.
  - `AuditEventContractTest.jsonMatchesCheckedInExample`: an event serialised with the kit's
    mapper equals `audit/audit-event-v1.json` as a JSON tree, and the example parses back to an
    equal event.
- [ ] **Step 2:** Run `bash scripts/build-sample.sh --kit-only` and `--stack servlet --kit-only`.
  Expected: `FAIL sample: build failed (kit-only)` (classes missing).
- [ ] **Step 3:** Implement the classes and edit `decisions.md`.
- [ ] **Step 4:** Run both `--kit-only` builds and `bash scripts/check-skill.sh decisions names`.
  Expected: `ok   sample kit-only …` twice, `ok   decisions`, `ok   names`.
- [ ] **Step 5: Commit**

```bash
git add skills/elioo-java-style/decisions.md skills/elioo-java-style/kit/common/src
git commit -m "feat(kit): P46 accepted; audit model — @AuditSecret, @AuditSubject, diff, event" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

### Task 2: `AuditOutbox` per stack, wiring, startup check and the ArchUnit rule

**Files:**
- Create `kit/servlet/src/main/java/{{rootPath}}/core/audit/`: `AuditOutbox.java`,
  `AuditJob.java`, `AuditConfig.java`, `AuditStartupCheck.java`.
- Create the same four in `kit/reactive/src/main/java/{{rootPath}}/core/audit/`.
- Modify both `kit/<stack>/src/main/resources/application.properties`: add
  `elioo.audit.enabled=false`, `elioo.audit.topic=${spring.application.name}.audit.v1`,
  `elioo.audit.service-version=${SERVICE_VERSION:unknown}`, each with a one-line reason comment
  (use the telemetry plan's version variable instead of `SERVICE_VERSION` if it names another).
- Modify both `ArchitectureTest.java`: rule field `audit_outbox_only_in_messaging_adapters`:
  no class outside `..adapter.out.messaging..` and `{{root}}.core.audit..` depends on
  `{{root}}.core.audit.AuditOutbox`.
- Create `tests/sample/violations/common/audit_outbox_only_in_messaging_adapters/files/services/meds/src/main/java/com/elioo/sample/vitalsign/application/service/AuditShortcut.java`
  (a `@Service` with an `AuditOutbox` field) and `EXPECT` (`audit_outbox_only_in_messaging_adapters`, then `AuditShortcut`).
- Tests: `kit/<stack>/src/integrationTest/java/{{rootPath}}/integration/audit/AuditOutboxIntegrationTest.java`
  and `kit/<stack>/src/test/java/{{rootPath}}/core/audit/AuditStartupCheckTest.java`, both stacks.
- Modify `scripts/check-skill.sh`: `KIT_COMMON_FILES`, `KIT_SERVLET_FILES`, `KIT_REACTIVE_FILES`
  list every new kit file; `check_kit` asserts `elioo.audit.enabled=false` in both
  `application.properties`.
- Modify `kit/README.md`: a row for `core/audit/*` (common and stacks) and for
  `common/src/test/resources/audit/*`.

**Interfaces:**
- Consumes: Task 1 (`AuditEventFactory`, `AuditActor`, `AuditTrace`, `AuditProperties`); the
  messaging plan's `OutboxWriter` (inserts one `outbox_event` row with topic, key, headers and JSON
  payload in the caller's transaction; servlet blocking, reactive `Mono`). Before Step 3, read its
  exact signature in both stacks and name it in `AuditOutbox`'s Javadoc; `AuditOutbox` is its only
  caller here. `MessagingProperties.enabled` (`elioo.messaging.enabled`). Servlet
  `CallerArgumentResolver.currentOrNull()`; reactive `ReactiveSecurityContextHolder` with
  `CallerArgumentResolver.toCaller` (make it package-visible to `core.audit` through a public
  static `callerOf(Authentication)` if needed). The telemetry plan's MDC fields `traceId` and
  `client-request-id`.
- Produces:

```java
// servlet
public class AuditOutbox {
    public void changed(String entityType, UUID entityId, Record before, Record after, AuditAction action);
    public void viewed(String entityType, UUID entityId, Record view, String purpose);
    public void viewedPage(String entityType, List<? extends Record> views, String purpose);
}
public final class AuditJob { public static <T> T run(String job, Supplier<T> work); }   // ScopedValue<String>
// reactive: same three methods returning Mono<Void>
public final class AuditJob { public static Function<Context, Context> named(String job); } // contextWrite(...)
```

- `AuditConfig` registers `AuditEventFactory` and `AuditOutbox` only when `elioo.audit.enabled=true`.
- `AuditStartupCheck` refuses startup (`IllegalStateException`, message names both properties) when
  audit is on and messaging is off.
- Servlet: refuses outside a transaction via `TransactionSynchronizationManager.isActualTransactionActive()`.
  Reactive: via `TransactionSynchronizationManager.forCurrentTransaction()`, `NoTransactionException`
  mapped to `IllegalStateException`. Reactive trace ids are read inside the chain through the same
  context propagation the reactive kit's logging uses (`ContextPropagationConfig`).

- [ ] **Step 1: Write the failing tests** (both stacks; Postgres Testcontainers; the outbox table as
  the messaging plan's own outbox integration test gets it; audit and messaging on in the test
  properties; the relay as that test runs it):
  - `writesOneOutboxRowInCallersTransaction`: inside a transaction, `changed("appointment", id, v1, v2, UPDATED)`
    → after commit one `outbox_event` row, topic `<app name>.audit.v1`, key `appointment:<id>`,
    headers `ce_id` = payload `auditId`, `ce_type` `<app name>.audit`; payload `changes` holds only
    the changed field.
  - `rollbackRemovesAuditRow`: the same, then the transaction throws → zero rows.
  - `refusedOutsideTransaction`: no transaction → `IllegalStateException`, zero rows.
  - `actorFromCaller`: a caller `u1` with roles `DOCTOR` → `actor` `u1`, `actorType` `USER`,
    `actorRoles` `["DOCTOR"]`.
  - `systemActorWithJobName`: no caller, inside `AuditJob` `"nightly-close"` → `actor`
    `system:nightly-close`, `SYSTEM`; no caller, no job → `system:<app name>`.
  - `traceIdAndClientRequestIdRecorded`: within an observed span with `client-request-id`
    `abc-1` in the MDC → payload `traceId` = the span's trace id, `clientRequestId` `abc-1`.
  - `pageRecordsOneRowPerSubject`: 4 views of 3 subjects → 3 rows.
  - reactive only: `recordsTraceIdOnReactiveChain` (the write runs after a `publishOn(boundedElastic)`
    and still carries the trace id).
  - `AuditStartupCheckTest`: `auditWithoutMessagingRefusesStartup`; `auditOffNeedsNoMessaging`;
    `auditOffHasNoOutboxBean`.
- [ ] **Step 2:** Run `--kit-only` on both stacks and
  `bash scripts/build-sample.sh --violation audit_outbox_only_in_messaging_adapters` (reactive).
  Expected: kit-only FAIL (classes missing); violation `FAIL sample: … the rule did not fire` or a
  compile failure.
- [ ] **Step 3:** Implement the classes, properties, rule, README rows and check-skill lists.
- [ ] **Step 4:** Run `--kit-only` on both stacks; the violation on `--stack reactive` and `--stack servlet`;
  `bash scripts/check-skill.sh all`. Expected: `ok   sample kit-only …` twice,
  `ok   sample --violation audit_outbox_only_in_messaging_adapters …` twice, every check-skill part `ok`.
- [ ] **Step 5: Commit**

```bash
git add skills/elioo-java-style/kit tests/sample/violations/common/audit_outbox_only_in_messaging_adapters scripts/check-skill.sh
git commit -m "feat(kit): AuditOutbox on both stacks — audit rows through the outbox, in the caller's transaction" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

### Task 3: The audited template slice

**Files:**
- Create `templates/common/main/application/port/out/dto/{{Feature}}AuditView.java` (record: `id`,
  `@AuditSubject UUID {{ownerCamel}}Id`, `type`, `value`; a `// FILL:` line on secrets:
  "annotate every password, token or key component `@AuditSecret`").
- Create `templates/common/main/application/mapper/{{Feature}}AuditViewMapper.java` (MapStruct,
  `{{Feature}}AuditView toView({{Feature}} domain)`).
- Create per stack `templates/<stack>/main/application/port/out/{{Feature}}AuditPort.java` and
  `templates/<stack>/main/adapter/out/messaging/{{Feature}}AuditAdapter.java`.
- Modify per stack `templates/<stack>/main/application/service/{{Feature}}Service.java`: `create`
  calls `auditPort.changed(null, view(saved), AuditAction.CREATED)` after the persistence write;
  `getOwn` becomes `@Transactional` and calls `auditPort.viewed(view(found), "VIEW_RECORD")` only
  after the record was found (comment: "a sensitive read; drop this call and `@Transactional` when
  the read is not sensitive").
- Modify per stack `templates/<stack>/test/application/service/{{Feature}}ServiceTest.java`
  (port calls) and create `templates/<stack>/integrationTest/{{Feature}}AuditTrailIntegrationTest.java`.
- Modify `templates/README.md` (Files table rows; "What the templates expect": `core/audit`,
  `core/messaging`, and `elioo.audit.enabled=true`, `elioo.messaging.enabled=true` in the
  service's `application.properties`; "delete the audit port, adapter, view, mapper and
  `*AuditTrailIntegrationTest` when the slice is not audited (§17)").
- Modify `scripts/build-sample.sh`: in every mode but `--kit-only`, append
  `tests/sample/application-properties.txt` to the rendered service's `application.properties`
  (create the mechanism unless the messaging plan already made one; then add the line to it).
  Create or extend that file with `elioo.audit.enabled=true`.
- Modify `scripts/check-skill.sh`: `TEMPLATE_COMMON_FILES`, `TEMPLATE_REACTIVE_FILES`,
  `TEMPLATE_SERVLET_FILES` gain the new files.

**Interfaces:**
- Consumes: Task 2 `AuditOutbox` (servlet `void`, reactive `Mono<Void>`), Task 1 `AuditAction`,
  `@AuditSubject`, `@AuditSecret`.
- Produces (the shape §17 and the demos copy):

```java
// servlet; reactive returns Mono<Void>
public interface {{Feature}}AuditPort {
    void changed({{Feature}}AuditView before, {{Feature}}AuditView after, AuditAction action);
    void viewed({{Feature}}AuditView view, String purpose);
}
@Component class {{Feature}}AuditAdapter implements {{Feature}}AuditPort   // entityType "{{table-kebab}}", entityId = view.id()
```

- [ ] **Step 1: Write the failing tests:**
  - `{{Feature}}ServiceTest`: `createAuditsCreatedAfterSave` (in-order verify: persistence
    `create`, then `auditPort.changed(null, view, CREATED)`), `refusedCreateAuditsNothing`,
    `getOwnAuditsView`, `getOwnOfAnotherOwnerAuditsNothing`.
  - `{{Feature}}AuditTrailIntegrationTest` (both stacks, real API, outbox rows read with
    `JdbcClient`/`DatabaseClient`, topic `{{service}}.audit.v1`):
    - `auditsChangeInSameTransaction`: a create → one row, `action` `CREATED`, `subjectId` the
      owner's id, `changes` keys exactly `type`, `value` (and `id`, `{{ownerCamel}}Id`); a create
      the domain refuses (400) → no row.
    - `auditsSensitiveRead`: a GET by id → one row, `action` `VIEWED`, `purpose` `VIEW_RECORD`,
      `actor` the token subject.
    - `doesNotAuditFailedRead`: another owner's id → 404 and no new row.
- [ ] **Step 2:** Run `bash scripts/build-sample.sh` (reactive) and `--stack servlet`.
  Expected: FAIL (types missing).
- [ ] **Step 3:** Implement the templates, README, `build-sample.sh` and check-skill changes.
- [ ] **Step 4:** Run `bash scripts/check-skill.sh all`; `build-sample.sh` full and `--functional`
  (reactive), full on servlet, `--kit-only` on both. Expected: all `ok`, counts reported.
- [ ] **Step 5: Commit**

```bash
git add skills/elioo-java-style/templates scripts/build-sample.sh scripts/check-skill.sh tests/sample/application-properties.txt
git commit -m "feat(templates): audited slice — audit view, port, adapter and the three tests to copy" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

### Task 4: Guide §17, RULES.md, SKILL.md, §4 and §9

**Files:**
- Create `skills/elioo-java-style/guide/17-audit-and-activity.md`, heading
  `## 17. Audit and activity`. Sections: what the two streams are and who reads them (spec §1);
  what to audit (entities whose changes settle a dispute or touch a patient; the service lists
  them in its README) and what not (every read, analytics); the audit view, `@AuditSubject`,
  `@AuditSecret` (secrets never; free text by decision); port and adapter; the call after the
  write in the same `@Transactional` method; the locking read (`findByIdForUpdate`,
  `findOwnedForUpdate`) before an audited update; sensitive reads (`VIEW_RECORD`,
  `EXPORT_RECORD`; one record; a list records one view per subject; a failed read records
  nothing); system jobs (`AuditJob`); the topic and its Strimzi files; activity records (emitted by
  the gateway; services do nothing); the audit service in `platform/audit/` (console, export,
  verify, retention; erasure does not remove audit rows); the tests to copy. `### Reactive` and
  `### Servlet` (the `Mono<Void>` port and the `then(...)` placement; the blocking port).
  Ends with `### Rules`:
  - **Enforced (kit)** Every write of an audited entity calls its audit port after the persistence
    write in the same transaction; `AuditOutbox` refuses outside a transaction
    (`AuditOutboxIntegrationTest`). (accepted: P46)
  - **Enforced (kit)** `@AuditSecret` components are never recorded, changed or not (`AuditDiffTest`). (accepted: P46)
  - **Enforced** Only `adapter/out/messaging/` uses `AuditOutbox` (`audit_outbox_only_in_messaging_adapters`). (accepted: P46)
  - **Convention** A sensitive read records a view after it succeeded, never before; a failed read records nothing. (accepted: P46)
  - **Convention** An audited update reads its row with `findByIdForUpdate` or `findOwnedForUpdate` first. (accepted: P46)
  - **Convention** Every audit view names its data subject with one `@AuditSubject` (a `UUID`), or none when no person is the subject. (accepted: P46)
  - **Convention** Each audited use case copies `auditsChangeInSameTransaction`, `auditsSensitiveRead` or `doesNotAuditFailedRead`. (accepted: P46)
  - **Convention** Audit values are never logged; logs carry the audit id and entity id only. (accepted: P46)
- Modify `guide/04-package-layout.md` (the tree gains `core/audit/`,
  `application/port/out/dto/<Feature>AuditView.java`, `adapter/out/messaging/<Feature>AuditAdapter.java`)
  and `guide/09-persistence.md` (one paragraph: audit columns stay; the audit trail is §17).
- Modify `scripts/check-skill.sh`: `GUIDE_HEADINGS` gains `## 17. Audit and activity`; the rule
  loop includes 17; the heading-count message says §0–§17; §17 phrases
  `@AuditSecret|@AuditSubject|AuditOutbox|auditsChangeInSameTransaction|auditsSensitiveRead|doesNotAuditFailedRead|findByIdForUpdate|VIEW_RECORD|.audit.v1|platform/audit`;
  `check_skill` requires `17-audit-and-activity.md`.
- Modify `SKILL.md` without adding lines (it must stay ≤ 200): the guide file list ends at
  `17-audit-and-activity.md`; job 2 adds "§17 when the slice's entity is audited"; the
  description names the triggers "audit trail", "who changed".
- Regenerate `RULES.md` with `python3 scripts/rules-index.py > skills/elioo-java-style/RULES.md`.
- Modify `README.md`: §17, `platform/audit/`, P46 in the layout and status.

**Interfaces:** Consumes the names produced by Tasks 1–3; produces none.

- [ ] **Step 1:** Add §17's heading and phrases to `check-skill.sh`. Run `bash scripts/check-skill.sh guide skill`.
  Expected: `FAIL guide: level-2 headings differ …` and `FAIL skill: missing phrase '17-audit-and-activity.md'`.
- [ ] **Step 2:** Write §17, the §4 and §9 edits, `SKILL.md`, `README.md`; regenerate `RULES.md`.
- [ ] **Step 3:** Run `bash scripts/check-skill.sh all`; `wc -l skills/elioo-java-style/SKILL.md`.
  Expected: every part `ok`; ≤ 200.
- [ ] **Step 4: Commit**

```bash
git add skills/elioo-java-style/guide skills/elioo-java-style/RULES.md skills/elioo-java-style/SKILL.md README.md scripts/check-skill.sh
git commit -m "docs(skill): guide §17 audit and activity; RULES, SKILL and §4/§9 updated" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

### Task 5: The audit service: project, schema, grants, migrate run mode, build script

**Files:**
- Create `skills/elioo-java-style/platform/audit/` as a Gradle project, package root
  `com.elioo.audit`: `settings.gradle`, `build.gradle`, `gradle/libs.versions.toml` (the kit
  catalog plus `testcontainers-kafka`, `testcontainers-minio`, `awssdk-s3`), `Dockerfile` (the
  kit's), `config/checkstyle/` (the servlet kit's).
- Copy into `src/main/java/com/elioo/audit/core/` the servlet kit's `core/` except `security/`,
  `flags/`, `base/`, `audit/`, and `messaging/`'s outbox writer, relay and republish runner (keep
  its listener-container error handling and `MessagingProperties`); set `elioo.messaging.relay`
  off as that plan names it.
- Create `src/main/java/com/elioo/audit/AuditApplication.java`, `RunMode.java`,
  `config/AuditServiceProperties.java`, `cli/MigrateRun.java`.
- Create `src/main/resources/application.properties`, `application-owner.properties`,
  `db/changelog/db.changelog-master.yaml` and changesets `create-audit-schema.sql`,
  `create-audit-event-table.sql`, `create-activity-record-table.sql`,
  `create-chain-tables.sql` (`stream_head`, `chain_anchor`), `create-audit-dedupe-table.sql`,
  `create-audit-quarantine-table.sql`, `create-partition-function.sql`, `grant-runtime-user.sql`
  (formatted SQL, `--changeset`, `--rollback`, `COMMENT ON` each table).
- Create `compose/init-users.sql` (owner and runtime roles, local passwords only) and
  `compose.yml` (`audit-postgres`, `audit-migrate` one-shot, `audit`), used by Task 17.
- Create `scripts/build-audit.sh` (no flag: wrapper from `build/.wrapper-cache` as
  `build-sample.sh` makes it, then `./gradlew build` in a copy under `build/audit/`; log in
  `build/audit-logs/build.log`; prints `ok   audit build` and the test counts; `--up` comes in Task 17).
- Tests in `src/integrationTest/java/com/elioo/audit/`: `SchemaIntegrationTest.java`,
  `GrantsIntegrationTest.java`; `src/test/java/com/elioo/audit/RunModeTest.java`.

**Interfaces:**
- Produces:

```java
public enum RunMode { SERVICE, MIGRATE, RETENTION, EXPORT, VERIFY;
    public static RunMode from(String[] args); }  // --elioo.audit.migrate | retention-run | export=… | verify; two at once → IllegalArgumentException
@ConfigurationProperties("elioo.audit")
public record AuditServiceProperties(List<String> topics, Period retention, Duration dedupeRetention, int partitionsAhead,
        String digestDestination, String digestKey, String digestCron, String verifyCron, String traceUrlTemplate,
        Console console, Activity activity) {
    public record Console(boolean enabled, Duration sessionIdle, boolean cookieSecure) {}
    public record Activity(String topic, Duration retention) {}   // bound from elioo.activity.*
}
```

- Every run mode other than `SERVICE` starts with `WebApplicationType.NONE`, Kafka listeners off
  and exits with the runner's code. `MIGRATE` and `RETENTION` activate profile `owner`, whose
  datasource user is `AUDIT_DB_MIGRATION_USER`; `SERVICE` never reads that variable and runs with
  `spring.liquibase.enabled=false`.
- Environment (each `${VAR:default}` in `application.properties` with its reason): `AUDIT_DB_URL`,
  `AUDIT_DB_USER`, `AUDIT_DB_PASSWORD`, `AUDIT_DB_MIGRATION_USER`, `AUDIT_DB_MIGRATION_PASSWORD`,
  `AUDIT_TOPICS`, `AUDIT_RETENTION` (`7y`), `ACTIVITY_RETENTION` (`180d`), `ACTIVITY_TOPIC`
  (`gateway.activity.v1`), `AUDIT_DIGEST_DESTINATION`, `AUDIT_DIGEST_KEY`, `AUDIT_DIGEST_CRON`
  (`0 30 2 * * *`), `AUDIT_VERIFY_CRON` (`0 0 3 * * *`), `AUDIT_TRACE_URL_TEMPLATE` (empty),
  `AUDIT_CONSOLE_ENABLED` (`true`), `AUDIT_OIDC_ISSUER_URI`, `AUDIT_CONSOLE_CLIENT_ID`,
  `AUDIT_CONSOLE_CLIENT_SECRET`, `AUDIT_COOKIE_SECURE` (`true`), `AUDIT_SESSION_IDLE` (`30m`), the
  Kafka variables of the messaging kit, `DB_POOL_MAX_SIZE` (`10`).
- Schema `audit`:
  - `audit_event` as spec §5.2 (`entity_id`, `subject_id` `uuid` null; `actor_roles text[]`;
    `changes jsonb`; `prev_hash`, `hash` `char(64)`; `actor_type` CHECK in `USER`, `SYSTEM`,
    `AUDITOR`), `PARTITION BY RANGE (occurred_at)`, primary key `(stream, seq, occurred_at)`,
    default partition `audit_event_default`, the four spec indexes.
  - `activity_record` (`id uuid`, `occurred_at`, `received_at`, `user_id`, `method`, `route`,
    `status int`, `duration_ms int`, `trace_id`, `client_ip inet`, `app_version`, `platform`,
    `gateway_instance`), same partitioning, default partition, indexes `(user_id, occurred_at)`,
    `(client_ip, occurred_at)`, `(trace_id)`.
  - `stream_head(stream text primary key, last_seq bigint, last_hash char(64))`;
    `chain_anchor(stream, seq, hash, anchored_at, primary key (stream, seq))`;
    `audit_dedupe(audit_id uuid primary key, received_at)`; `audit_quarantine(id uuid primary key,
    topic, partition int, record_offset bigint, record_key bytea, record_value bytea, headers jsonb,
    error_class text, quarantined_at)`.
  - Function `audit.ensure_month_partitions(p_parent regclass, p_first_month date, p_months int)`
    (plpgsql): creates `<parent>_yYYYYmMM` for each month; when the default partition already holds
    rows of that month, it creates the table detached, moves those rows, then attaches it, in the
    one call. The migration calls it for both tables from the current month, 4 months.
  - Grants per Global Constraints, to the user named by the Liquibase parameter `runtimeUser`
    (`spring.liquibase.parameters.runtimeUser=${AUDIT_DB_USER}`).

- [ ] **Step 1: Write the failing tests:**
  - `RunModeTest`: no flag → `SERVICE`; each flag → its mode; `migrate` plus `verify` → `IllegalArgumentException`.
  - `SchemaIntegrationTest` (Postgres Testcontainers, roles from `init-users.sql`, migrate run as owner):
    `partitionsExistForFourMonths`, `outOfRangeRowLandsInDefault`,
    `ensureMovesRowsOutOfDefault` (insert a row dated 6 months ahead, call the function for that
    month → the row is in the new partition, default empty).
  - `GrantsIntegrationTest` as the runtime user: `runtimeUserCannotUpdateOrDelete` (`UPDATE` and
    `DELETE` on `audit_event`, `audit_dedupe`, `chain_anchor`, `audit_quarantine`,
    `activity_record`, `DELETE` and `TRUNCATE` on `stream_head` → SQLState `42501`);
    `runtimeUserCanInsertAndSelect`; `runtimeUserCanUpdateStreamHead`;
    `runtimeUserCannotCreatePartitions` (calling the function → `42501`).
  - `serviceModeNeverReadsOwnerCredentials`: a context in `SERVICE` mode with
    `AUDIT_DB_MIGRATION_PASSWORD` unset starts.
- [ ] **Step 2:** Run `bash scripts/build-audit.sh`. Expected: `FAIL audit: build failed`.
- [ ] **Step 3:** Implement the project, changesets, run mode dispatch and the script.
- [ ] **Step 4:** Run `bash scripts/build-audit.sh`. Expected: `ok   audit build` with the counts.
- [ ] **Step 5: Commit**

```bash
git add skills/elioo-java-style/platform/audit scripts/build-audit.sh
git commit -m "feat(audit): service skeleton — schema, monthly partitions, two users, migrate run mode" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

### Task 6: Canonical JSON, hash chain and the append path

**Files:**
- Create in `platform/audit/src/main/java/com/elioo/audit/chain/`: `CanonicalJson.java`,
  `ChainHash.java`, `ChainRow.java`; in `store/`: `AuditEventStore.java`, `StreamForkedException.java`;
  in `ingest/`: `IncomingAuditEvent.java` (the record shown in Task 7, created here because
  `append` takes it).
- Tests: `src/test/java/com/elioo/audit/chain/CanonicalJsonTest.java`, `ChainHashTest.java`;
  `src/integrationTest/java/com/elioo/audit/store/AuditEventStoreIntegrationTest.java`.

**Interfaces:**
- Produces:

```java
public record ChainRow(String stream, long seq, UUID auditId, String service, String serviceVersion, String entityType,
        UUID entityId, UUID subjectId, String action, String actor, String actorType, List<String> actorRoles,
        Instant occurredAt, Instant receivedAt, String traceId, String clientRequestId, JsonNode changes, String purpose) {}
public final class CanonicalJson { public static String of(ChainRow row); }
public final class ChainHash {
    public static final String GENESIS = "0".repeat(64);
    public static String next(String prevHash, ChainRow row);      // hex SHA-256 over UTF-8 prevHash + CanonicalJson.of(row)
}
public class AuditEventStore {
    public enum Outcome { STORED, DUPLICATE }
    @Transactional public Outcome append(String stream, IncomingAuditEvent event);
}
```

- Canonical JSON (pinned by the test vector): keys are the column names (snake_case) of
  `ChainRow`'s components, sorted by code point; no whitespace; strings escaped per RFC 8259 with
  only `"`, `\` and characters below U+0020 escaped (`\b \f \n \r \t`, else `\u00XX`); integers as
  plain decimals; other numbers `BigDecimal.stripTrailingZeros().toPlainString()`; times
  `yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'` UTC; null kept; arrays in order; `changes` canonicalised
  recursively.
- `append`, one transaction: `insert into audit_dedupe … on conflict do nothing` (0 rows →
  `DUPLICATE`, nothing else written); ensure the `stream_head` row (`insert … (stream, 0, GENESIS)
  on conflict do nothing`); read it; `seq = last_seq + 1`; truncate times to microseconds; compute
  the hash; insert `audit_event` with `received_at` from the `Clock`; `update stream_head set
  last_seq, last_hash where stream = ? and last_hash = ?`; 0 rows → `StreamForkedException`
  (rolls back; classified transient by Task 7, so the retry re-reads the head).

- [ ] **Step 1: Write the failing tests:**
  - `CanonicalJsonTest`: `keysSortedNoWhitespace`; `numbersNormalised` (`5.50` → `5.5`,
    `1E+3` → `1000`); `unicodeKeptLiteral` (`"é"` unescaped, U+0007 as `\u0007`);
    `timesMicroseconds`.
  - `ChainHashTest.matchesTestVector`: a fixed `ChainRow` → the canonical string literal and
    hash literal pinned in the test, both produced once with `printf '%s%s' "$GENESIS" "$json" |
    shasum -a 256` and recorded in a comment.
  - `AuditEventStoreIntegrationTest`:
    - `firstRowChainsToGenesis`; `secondRowChainsToFirst` (`prev_hash` = first `hash`,
      `seq` 2, `stream_head` at 2).
    - `duplicateStoredOnce`: the same `auditId` twice → `STORED`, `DUPLICATE`; one row.
    - `secondWriterRefusedByStreamHead`: two transactions read the head of one stream, a latch
      lets both insert; the second commit attempt throws `StreamForkedException`; one row, chain intact.
    - `nanosecondTimeVerifiesAfterRoundTrip` (Review Focus 3): `occurredAt` with nanoseconds →
      the hash recomputed from the row read back equals the stored hash.
    - `jsonbRoundTripKeepsHash`: `changes` with `1.50`, nested objects in reverse key order and
      non-ASCII text → recomputed hash from the `jsonb` read back equals the stored one.
- [ ] **Step 2:** Run `bash scripts/build-audit.sh`. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `bash scripts/build-audit.sh`. Expected: `ok   audit build`.
- [ ] **Step 5: Commit**

```bash
git add skills/elioo-java-style/platform/audit
git commit -m "feat(audit): canonical JSON, per-stream hash chain, stream_head guard, dedupe" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

### Task 7: Audit ingest: listener, validation, quarantine

**Files:**
- Create in `platform/audit/src/main/java/com/elioo/audit/ingest/`: `AuditRecordReader.java`, `AuditEventListener.java`, `QuarantineRecoverer.java`,
  `IngestConfig.java`; in `store/`: `QuarantineStore.java`.
- Test: `src/integrationTest/java/com/elioo/audit/ingest/AuditIngestIntegrationTest.java`
  (Testcontainers Kafka and Postgres); `src/test/java/com/elioo/audit/ingest/AuditRecordReaderTest.java`.

**Interfaces:**
- Consumes: Task 6 `AuditEventStore.append`, `StreamForkedException`; the messaging kit's
  listener error handling (transient: retry in place, back-off 1 s to 60 s, no limit; other: 3
  attempts), with its recoverer replaced by `QuarantineRecoverer`.
- Produces:

```java
public record IncomingAuditEvent(UUID auditId, String service, String serviceVersion, String entityType, UUID entityId,
        UUID subjectId, String action, String actor, String actorType, List<String> actorRoles, Instant occurredAt,
        String traceId, String clientRequestId, JsonNode changes, String purpose) {}
public final class AuditRecordReader { public IncomingAuditEvent read(byte[] value); }  // throws InvalidAuditRecordException
public class QuarantineStore { public void quarantine(ConsumerRecord<byte[], byte[]> record, Class<? extends Throwable> error); }
```

- Listener: `@KafkaListener(topics = "#{auditServiceProperties.topics()}", groupId = "audit")`,
  record listener, `byte[]` key and value, stream `topic + ":" + partition`, offsets committed
  after the transaction. Transient: database unavailable, `StreamForkedException`. Everything else
  (including `InvalidAuditRecordException`) → 3 attempts → `audit_quarantine`, then the partition
  moves on. A failing quarantine insert is retried in place; nothing is skipped.
- Reader rules: Jackson `STRICT_DUPLICATE_DETECTION` on; unknown fields ignored; required
  `auditId`, `service`, `entityType`, `action`, `actor`, `actorType`, `occurredAt`; `actorType`
  must be `USER` or `SYSTEM`; `changes` an object or null.
- Metrics: `audit.ingest.stored`, `audit.ingest.duplicates` (counters), `audit.quarantine.records`
  (gauge from `select count(*)`).

- [ ] **Step 1: Write the failing tests:**
  - `AuditRecordReaderTest`: `readsSpecExample` (the kit's `audit-event-v1.json`, copied to
    `src/test/resources/contract/`); `missingAuditIdRefused`; `serviceCannotClaimAuditor`
    (Review Focus 5); `duplicateKeyIsQuarantined` → `InvalidAuditRecordException`;
    `unknownFieldIgnored`.
  - `AuditIngestIntegrationTest`:
    - `storesInPartitionOrder`: 20 events on one key → `seq` 1..20 on stream
      `appointment.audit.v1:<p>`, chain intact.
    - `duplicateDeliveryStoredOnce`: the same record produced twice → one row.
    - `poisonAuditRecordIsQuarantinedNotDeadLettered`: invalid JSON → one `audit_quarantine` row
      with topic, partition, offset, raw bytes and `error_class`, no exception message anywhere in
      the row; the next valid record is stored; `AdminClient.listTopics()` shows no `dlt` topic.
    - `databaseDownPausesAndRecovers`: stop Postgres, produce 3 events, start it → 3 rows,
      0 quarantined.
- [ ] **Step 2:** Run `bash scripts/build-audit.sh`. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `bash scripts/build-audit.sh`. Expected: `ok   audit build`.
- [ ] **Step 5: Commit**

```bash
git add skills/elioo-java-style/platform/audit
git commit -m "feat(audit): consume *.audit.v1 in order; quarantine, never dead letters" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

### Task 8: Activity ingest

**Files:**
- Create in `platform/audit/src/main/java/com/elioo/audit/ingest/`: `ActivityRecord.java`,
  `ActivityRecordReader.java`, `RouteSanitiser.java`, `ActivityListener.java`; in `store/`:
  `ActivityStore.java`.
- Create `src/test/resources/contract/activity-record-v1.json`, the record the gateway emits per
  spec §5.6 (`time`, `userId`, `method`, `route`, `status`, `durationMs`, `traceId`, `clientIp`,
  `appVersion`, `platform`, `gatewayInstance`); the gateway plan reuses this file as its contract.
- Tests: `src/test/java/com/elioo/audit/ingest/RouteSanitiserTest.java`,
  `ActivityRecordReaderTest.java`; `src/integrationTest/java/com/elioo/audit/ingest/ActivityIngestIntegrationTest.java`.

**Interfaces:**
- Produces:

```java
public record ActivityRecord(Instant time, String userId, String method, String route, int status, int durationMs,
        String traceId, String clientIp, String appVersion, String platform, String gatewayInstance) {}
public final class RouteSanitiser {
    public record Result(String route, boolean changed) {}
    public static Result sanitise(String route);   // drops "?…" and "#…"; a UUID or all-digit segment → "{id}"
}
public class ActivityStore { public void insertAll(List<ActivityRecord> records); }   // one JDBC batch
```

- Listener: batch listener, group `audit-activity`, topic `elioo.activity.topic`. Unreadable
  records (bad JSON, missing `time`, `method` or `route`) are dropped and counted
  (`activity.poison.dropped`); a database failure retries the whole batch in place (duplicates
  tolerated); `activity.stored`, `activity.sanitised` counters.

- [ ] **Step 1: Write the failing tests:**
  - `RouteSanitiserTest`: `/api/v2/appointment/patient/bookings/3f9c…uuid` →
    `/api/v2/appointment/patient/bookings/{id}`; `/x/42/y` → `/x/{id}/y`; `/x/v2` unchanged;
    `/x?patient=7` → `/x`, `changed` true.
  - `ActivityRecordReaderTest`: reads the contract file; `missingTimeRefused`.
  - `ActivityIngestIntegrationTest`: `storesBatch` (100 records → 100 rows);
    `poisonDroppedAndCounted` (1 bad of 10 → 9 rows, counter 1, nothing in quarantine);
    `sanitisesRouteFromOlderEmitter` (Review Focus 2: route with a UUID and `?q=1` stored as
    `…/{id}`, counter 1); `duplicatesTolerated`.
- [ ] **Step 2:** Run `bash scripts/build-audit.sh`. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `bash scripts/build-audit.sh`. Expected: `ok   audit build`.
- [ ] **Step 5: Commit**

```bash
git add skills/elioo-java-style/platform/audit
git commit -m "feat(audit): activity records — batched, lossy, routes masked again" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

### Task 9: Verification and signed head digests

**Files:**
- Create in `platform/audit/src/main/java/com/elioo/audit/chain/`: `ChainVerifier.java`,
  `VerificationReport.java`; in `digest/`: `HeadDigest.java`, `DigestSigner.java`,
  `DigestDestination.java`, `FileDigestDestination.java`, `S3DigestDestination.java`,
  `DigestJob.java`, `VerifyJob.java`.
- Tests: `src/test/java/com/elioo/audit/digest/DigestSignerTest.java`;
  `src/integrationTest/java/com/elioo/audit/chain/ChainVerifierIntegrationTest.java`,
  `src/integrationTest/java/com/elioo/audit/digest/S3DigestDestinationIntegrationTest.java` (MinIO).

**Interfaces:**
- Produces:

```java
public record VerificationReport(boolean intact, Instant checkedAt, List<StreamResult> streams) {
    public enum Problem { HASH_MISMATCH, PREV_HASH_MISMATCH, MISSING_ROW, HEAD_MISMATCH, DIGEST_MISMATCH, DIGEST_SIGNATURE_INVALID }
    public record StreamResult(String stream, long rowsChecked, Long firstBrokenSeq, Problem problem) {}
}
public class ChainVerifier {
    public VerificationReport verifyAll();
    public VerificationReport verifyEntity(String entityType, UUID entityId);   // every stream holding that entity
}
public record HeadDigest(Instant createdAt, List<Head> heads, String signature) { public record Head(String stream, long lastSeq, String lastHash) {} }
public final class DigestSigner { public DigestSigner(byte[] key); public HeadDigest sign(Instant at, List<HeadDigest.Head> heads); public boolean valid(HeadDigest d); }
public interface DigestDestination { void write(HeadDigest d); List<HeadDigest> readAll(); Optional<byte[]> read(String name); List<String> latestNames(int n); }
```

- Verification per stream, rows read in `seq` order with a cursor: each row's hash recomputed;
  its expected `prev_hash` is the previous row's hash, else the `chain_anchor` row
  `(stream, seq − 1)`, else `GENESIS` when `seq` is 1, else `MISSING_ROW`; `stream_head` must
  equal the last row or anchor; every digest's signature must hold and each head
  `(stream, lastSeq, lastHash)` must match the row or anchor at that seq. The first problem per
  stream is reported with its seq.
- Digest file `audit-heads-<yyyyMMdd'T'HHmmss'Z'>.json`; signature = hex HMAC-SHA-256 over the
  canonical JSON of `createdAt` and `heads`. S3: `PutObject` with `ObjectLockMode.COMPLIANCE`,
  retain-until = now + `elioo.audit.retention`; endpoint and region from
  `AUDIT_DIGEST_S3_ENDPOINT`, `AUDIT_DIGEST_S3_REGION`; credentials from the AWS default chain.
  A destination of neither form refuses startup.
- `DigestJob` (`elioo.audit.digest-cron`) and `VerifyJob` (`elioo.audit.verify-cron`) are
  scheduled in `SERVICE` mode only; gauges `audit.chain.intact` (1, 0, −1 before the first run) and
  `audit.digest.last-written` (epoch seconds).

- [ ] **Step 1: Write the failing tests:**
  - `DigestSignerTest`: `signedDigestValidates`; `changedHeadInvalidates`; `otherKeyInvalidates`.
  - `ChainVerifierIntegrationTest` (rows appended through `AuditEventStore`):
    `intactChainVerifies`; `editAsOwnerReportedAtTheRow` (owner updates `changes` of seq 7 of 12 →
    `HASH_MISMATCH` at 7); `deletedRowReported` (owner deletes seq 5 of 12 → first problem
    `MISSING_ROW` at 5); `ownerRewriteCaughtByDigest` (digest written, then the owner
    edits seq 3 and recomputes every later hash and `stream_head` → `DIGEST_MISMATCH`);
    `tamperedDigestReported` (`DIGEST_SIGNATURE_INVALID`); `verifyEntityChecksItsStreams`.
  - `S3DigestDestinationIntegrationTest`: `writesToObjectLockedBucket` (bucket with object lock,
    object retention mode `COMPLIANCE`); `overwriteRefused` (deleting the version fails);
    `readAllReturnsWritten`.
- [ ] **Step 2:** Run `bash scripts/build-audit.sh`. Expected: FAIL.
- [ ] **Step 3:** Implement; pin `awssdk-s3` in the catalog after checking Maven Central.
- [ ] **Step 4:** Run `bash scripts/build-audit.sh`. Expected: `ok   audit build`.
- [ ] **Step 5: Commit**

```bash
git add skills/elioo-java-style/platform/audit
git commit -m "feat(audit): chain verification and signed head digests outside the database" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

### Task 10: Retention run mode

**Files:**
- Create in `platform/audit/src/main/java/com/elioo/audit/retention/`: `RetentionRun.java`,
  `PartitionMaintenance.java`.
- Create `src/integrationTest/java/com/elioo/audit/retention/RetentionIntegrationTest.java`.

**Interfaces:**
- Consumes: Task 5 `ensure_month_partitions`, `RunMode.RETENTION`, profile `owner`; Task 9
  `ChainVerifier`.
- Produces: `RetentionRun implements ApplicationRunner` (exit 0 done, 1 failed) and

```java
public class PartitionMaintenance {
    public void ensureAhead(LocalDate today);           // current month + partitionsAhead, both tables
    public List<String> dropExpired(LocalDate today);   // names dropped
    public int pruneDedupe(Instant now);                // older than dedupeRetention
    public int pruneQuarantine(Instant now);            // older than the audit retention
}
```

- Before an `audit_event` partition is dropped, in the same transaction: every row of that
  partition whose successor `(stream, seq + 1)` is not in that partition is copied to
  `chain_anchor` (`stream`, `seq`, `hash`). A partition is expired when its upper bound is before
  `today − retention`; the default partition is never dropped. Activity partitions are dropped
  with no anchor. Each step logs one INFO line with counts and names, never row values.

- [ ] **Step 1: Write the failing tests** (owner datasource, a fixed `Clock`):
  - `createsPartitionsAhead`; `createsMonthHoldingRowsInDefault`.
  - `dropsExpiredAuditPartition` (retention `1y`, a partition 14 months old → dropped, one 11
    months old kept); `dropsExpiredActivityPartition` (`180d`).
  - `verificationSurvivesDropThroughAnchor`: a stream spanning two months, the older dropped →
    `ChainVerifier.verifyAll().intact()` true.
  - `interleavedMonthsVerifyAfterDrop` (Review Focus 4): one stream with seq 1–3 dated November,
    seq 4 dated 1 December, seq 5 dated 30 November (a late outbox row), seq 6–8 dated December;
    November dropped → intact (seq 4 and 6 chain through anchors 3 and 5), and an owner edit of
    seq 7 is still reported at 7.
  - `prunesDedupeAfter30Days`; `runtimeUserCannotRunRetention` (as runtime user → exit 1, nothing
    dropped).
- [ ] **Step 2:** Run `bash scripts/build-audit.sh`. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `bash scripts/build-audit.sh`. Expected: `ok   audit build`.
- [ ] **Step 5: Commit**

```bash
git add skills/elioo-java-style/platform/audit
git commit -m "feat(audit): retention run mode — partitions ahead, anchors, expiry, dedupe prune" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

### Task 11: Console security and self-audit

**Files:**
- Create in `platform/audit/src/main/java/com/elioo/audit/console/`: `ConsoleSecurityConfig.java`,
  `RealmRolesMapper.java`, `ConsoleAuditor.java`, `SignInAuditListener.java`.
- Create `src/main/resources/templates/layout.html`, `refused.html`.
- Tests: `src/test/java/com/elioo/audit/console/RealmRolesMapperTest.java`;
  `src/integrationTest/java/com/elioo/audit/console/ConsoleSecurityIntegrationTest.java`.

**Interfaces:**
- Consumes: Task 6 `AuditEventStore.append` on stream `console`.
- Produces:

```java
public class ConsoleAuditor {
    public enum Action { SIGN_IN, SIGN_IN_REFUSED, SEARCH, EXPORT, VERIFY, DIGEST_DOWNLOAD, DIGEST_WRITE }
    public void record(Action action, String actor, List<String> roles, UUID subjectId, Map<String, String> query); // up to 3 tries on StreamForkedException
}
public class RealmRolesMapper implements GrantedAuthoritiesMapper { }  // ID-token realm_access.roles → ROLE_<UPPER>
```

- `ConsoleAuditor` is a bean in every mode (the run modes of Task 13 use it with the console off).
- Self-audit row: `service` `audit`, `entity_type` `console`, `entity_id` null, `subject_id` the
  searched subject when there is one, `action` the enum name, `actor_type` `AUDITOR`, `changes`
  `{"query": {"before": null, "after": {…params…}}}`, `trace_id` of the request.
- Security: `oauth2Login` (registration `keycloak`, provider endpoints from
  `AUDIT_OIDC_ISSUER_URI`, or, when the issuer is not reachable from inside the container, the
  explicit `authorization-uri`, `token-uri`, `jwk-set-uri` properties documented in the README);
  every path but `/actuator/health` needs `ROLE_AUDITOR`; an authenticated user without it gets 403
  `refused.html` and a `SIGN_IN_REFUSED` row; CSRF on; session cookie `HttpOnly`, `Secure`
  (`AUDIT_COOKIE_SECURE`), `SameSite=Lax` (the OIDC redirect back is cross-site); idle timeout
  `AUDIT_SESSION_IDLE`; frame denial, no sniffing, a strict content security policy (no inline
  script). `AUDIT_CONSOLE_ENABLED=false`: no login, every non-actuator path 404.

- [ ] **Step 1: Write the failing tests:**
  - `RealmRolesMapperTest`: `auditorFromIdToken` (`realm_access.roles` `["auditor","offline_access"]`
    → contains `ROLE_AUDITOR`); `missingClaimNoRoles`; `nonListClaimNoRoles`.
  - `ConsoleSecurityIntegrationTest` (MockMvc `oidcLogin()`):
    `anonymousRedirectedToLogin` (302 to `/oauth2/authorization/keycloak`);
    `consoleRefusesUserWithoutAuditor` (403 and one `SIGN_IN_REFUSED` row on stream `console`);
    `auditorReachesConsole`; `signInIsAudited` (an `AuthenticationSuccessEvent` → one `SIGN_IN`
    row); `postWithoutCsrfRefused`; `securityHeadersSet`; `consoleDisabledAnswers404`.
- [ ] **Step 2:** Run `bash scripts/build-audit.sh`. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `bash scripts/build-audit.sh`. Expected: `ok   audit build`.
- [ ] **Step 5: Commit**

```bash
git add skills/elioo-java-style/platform/audit
git commit -m "feat(audit): console sign-in with oauth2Login and the auditor role; the console audits itself" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

### Task 12: Console pages: search, diff, activity, CSV, verify, digests, quarantine

**Files:**
- Create in `platform/audit/src/main/java/com/elioo/audit/console/`: `AuditSearch.java`,
  `AuditSearchController.java`, `ActivitySearchController.java`, `CsvExport.java`,
  `VerifyController.java`, `DigestController.java`, `QuarantineController.java`; in `store/`:
  `AuditQueries.java`, `ActivityQueries.java`.
- Create templates `audit.html`, `activity.html`, `verify.html`, `digests.html`,
  `quarantine.html`, `unavailable.html` (plain, server-rendered).
- Tests: `src/test/java/com/elioo/audit/console/CsvExportTest.java`;
  `src/integrationTest/java/com/elioo/audit/console/ConsolePagesIntegrationTest.java`.

**Interfaces:**
- Consumes: Task 11 `ConsoleAuditor`; Task 9 `ChainVerifier`, `DigestDestination`, `DigestJob`.
- Produces:

```java
public record AuditSearch(UUID subjectId, String entityType, UUID entityId, String actor, String traceId,
        Instant from, Instant to, int page) {
    public static AuditSearch of(Map<String, String> params, Clock clock);   // default range: the last 30 days; page size 50
    public Map<String, String> asQuery();                                     // what the self-audit and the CSV header record
}
public class AuditQueries {
    public List<AuditRow> search(AuditSearch search);
    public void stream(AuditSearch search, Consumer<AuditRow> each);         // cursor, fetch size 500, read-only transaction
}
public final class CsvExport {
    public static String headerRow(Map<String, String> query, Instant exportedAt);
    public static String row(AuditRow row);
    public static String flattenChanges(JsonNode changes);                   // "status: REQUESTED → CONFIRMED; reason: … → …"
}
```

- Routes (auditor only): `GET /` → `/audit`; `GET /audit` (form and results: who, when, action,
  purpose, a before/after table per row, a trace link from `elioo.audit.trace-url-template` with
  `{traceId}` when set); `GET /audit/export.csv` (`text/csv; charset=UTF-8`,
  `StreamingResponseBody`); `GET /activity` (user, IP, time range; a trace link per row as on
  `/audit`); `GET /verify`,
  `POST /verify` (all streams, or `entityType` + `entityId`); `GET /digests` (latest 30 names),
  `GET /digests/{name}` (download), `POST /digests` (write one now); `GET /quarantine` (count and
  topic, partition, offset, error class, time; never values). Each search, export, verify, digest
  download and digest write calls `ConsoleAuditor.record` before the result is produced.
- Database unavailable → status 503, `unavailable.html`.

- [ ] **Step 1: Write the failing tests:**
  - `CsvExportTest`: `quotesCommaQuoteAndNewline` (`a,b` → `"a,b"`; `say "hi"` → `"say ""hi"""`;
    a line break quoted); `csvNeutralisesFormulaCells` (Review Focus 1: `=1+1`, `+1`, `-1`, `@x`
    → `'=1+1` …); `flattensChanges` (`status: REQUESTED → CONFIRMED`); `headerRowHasQueryAndTime`.
  - `ConsolePagesIntegrationTest` (rows appended through `AuditEventStore`):
    `searchBySubjectShowsDiff` (HTML has the before and after cells); `searchByEntityActorTrace`;
    `searchesAndExportsAreAudited` (one `SEARCH` and one `EXPORT` row with the query and
    `subject_id`); `exportStreamsOneRowPerEvent` (1 header row, 1 column row, n rows);
    `searchFailsWhenSelfAuditCannotBeWritten` (self-audit insert fails → 503, no results
    returned); `verifyPageReportsIntactAndBroken`; `verifyIsAudited`; `activityTabSearchesByUserAndIp`;
    `digestDownloadIsAudited`; `quarantinePageShowsCountWithoutValues`;
    `consoleAnswers503WhenDatabaseDown`.
- [ ] **Step 2:** Run `bash scripts/build-audit.sh`. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `bash scripts/build-audit.sh`. Expected: `ok   audit build`.
- [ ] **Step 5: Commit**

```bash
git add skills/elioo-java-style/platform/audit
git commit -m "feat(audit): console search with before/after, activity tab, CSV export, verify, digests" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

### Task 13: Export and verify run modes (Firebase systems)

**Files:**
- Create `platform/audit/src/main/java/com/elioo/audit/cli/ExportRun.java`, `VerifyRun.java`.
- Test: `src/integrationTest/java/com/elioo/audit/cli/RunModesIntegrationTest.java`.

**Interfaces:**
- Consumes: `RunMode.EXPORT`, `RunMode.VERIFY`; Task 12 `AuditSearch`, `AuditQueries.stream`,
  `CsvExport`; Task 9 `ChainVerifier`; Task 11 `ConsoleAuditor` (rows `EXPORT`, `VERIFY`, actor
  the operator).
- Produces: `ExportRun` and `VerifyRun` as `ApplicationRunner`s with exit codes.
  - Arguments: `--elioo.audit.export=subject:<uuid>|entity:<type>:<uuid>|actor:<id>`,
    `--elioo.audit.from=<ISO instant>`, `--elioo.audit.to=<ISO instant>`,
    `--elioo.audit.out=<file>` (default `./audit-export-<yyyyMMdd'T'HHmmss'Z'>.csv`),
    `--elioo.audit.operator=<name>` (required for both); `--elioo.audit.verify` writes the report
    as text to `--elioo.audit.out` or stdout.
  - Exit: 0 done (verify: intact); 1 verify found a problem or the run failed; 2 usage error, with
    one line naming the bad argument.

- [ ] **Step 1: Write the failing tests:** `exportWritesCsvAndIsAudited` (file has the header row
  and the subject's rows; one `EXPORT` row with actor the operator); `exportWithoutOperatorExits2`;
  `badExportKindExits2`; `verifyIntactExits0`; `verifyBrokenExits1AndNamesTheRow`;
  `runModesStartNoListenerAndNoWebServer`.
- [ ] **Step 2:** Run `bash scripts/build-audit.sh`. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `bash scripts/build-audit.sh`. Expected: `ok   audit build`.
- [ ] **Step 5: Commit**

```bash
git add skills/elioo-java-style/platform/audit
git commit -m "feat(audit): export and verify run modes for systems without the console" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

### Task 14: Keycloak overlay: the audit console client

**Files:**
- Modify `skills/elioo-java-style/platform/keycloak/overlay.env.example`: `AUDIT_CONSOLE_CLIENT_ID`
  (example `health-audit`) and `AUDIT_CONSOLE_BASE_URL` (example `https://audit.internal.example`),
  both optional, with a comment.
- Modify `platform/keycloak/apply-overlay.sh`: when both are set (one set alone → stop with both
  names, change nothing), ensure, with the overlay's existing lookup, merge and report rules:
  - realm role `auditor`;
  - a confidential client `AUDIT_CONSOLE_CLIENT_ID`: standard flow on, direct grants, implicit
    and service accounts off, PKCE S256, redirect URI `<AUDIT_CONSOLE_BASE_URL>/login/oauth2/code/keycloak`,
    post-logout redirect `<AUDIT_CONSOLE_BASE_URL>/`, no web origins;
  - on that client a protocol mapper `realm roles in ID token` (`oidc-usermodel-realm-role-mapper`,
    `claim.name=realm_access.roles`, `multivalued=true`, `id.token.claim=true`,
    `access.token.claim=true`, `userinfo.token.claim=true`, `jsonType.label=String`).
  - It prints where to read the client secret (into the audit service's secret store as
    `AUDIT_CONSOLE_CLIENT_SECRET`). No audience scope (the console's tokens reach no service).
- Modify `platform/keycloak/conformance.sh` (configuration level, when both keys are set): the
  client exists, is confidential, has standard flow on and direct grants off, the mapper has
  `id.token.claim=true`, the role `auditor` exists.
- Modify the overlay env file that `platform/keycloak/compose.yml`'s one-shot reads: set
  `AUDIT_CONSOLE_CLIENT_ID=demo-audit`, `AUDIT_CONSOLE_BASE_URL` to the smoke's console address.
- Modify `platform/keycloak/README.md` and `GO-LIVE.md`: the two keys, the role, who gets it.

**Interfaces:**
- Consumes: the overlay plan's `apply-overlay.sh` lookup/merge helpers, `conformance.sh`, and
  `scripts/build-keycloak-overlay.sh` (runs the overlay twice and the conformance check).
- Produces: client `<AUDIT_CONSOLE_CLIENT_ID>` with redirect `…/login/oauth2/code/keycloak`, used by
  Task 11's registration id and Task 17.

- [ ] **Step 1:** Add the conformance checks and the demo env keys first. Run
  `bash scripts/build-keycloak-overlay.sh`. Expected: FAIL, naming the missing audit client.
- [ ] **Step 2:** Implement the overlay change and the docs.
- [ ] **Step 3:** Run `bash scripts/build-keycloak-overlay.sh`. Expected: ok; the second overlay
  run reports no changes; conformance passes both levels. Run `bash scripts/check-skill.sh all`.
  Expected: all `ok`.
- [ ] **Step 4: Commit**

```bash
git add skills/elioo-java-style/platform/keycloak
git commit -m "feat(keycloak): overlay ensures the audit console client, its roles mapper and the auditor role" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

### Task 15: Kafka files, Kubernetes manifests, README and GO-LIVE

**Files:**
- Create `skills/elioo-java-style/platform/kafka/strimzi/topics/appointment.audit.v1.yaml`
  (`partitions: 3`, `replicas: 3`, `cleanup.policy: delete`, `retention.ms: 604800000`,
  `min.insync.replicas: 2`) and `gateway.activity.v1.yaml` (`partitions: 6`, `replicas: 3`,
  `cleanup.policy: delete`, `retention.ms: 259200000`, `min.insync.replicas: 2`), named like the
  folder's existing files.
- Create `platform/kafka/strimzi/users/audit.yaml`: read and describe on every audit topic listed
  and `gateway.activity.v1`; read on groups `audit` and `audit-activity`; no write anywhere.
- Modify `platform/kafka/strimzi/users/appointment.yaml`: write and describe on
  `appointment.audit.v1`.
- Create `platform/audit/k8s/`: `deployment.yaml` (1 replica, `strategy: Recreate`, probes,
  resources, runtime DB, digest key, console client secret and Kafka secrets by reference, no
  owner credentials), `service.yaml`, `ingress-internal.yaml` (an internal ingress class, with a
  comment that the public gateway never routes it), `networkpolicy.yaml` (ingress only from the
  internal ingress namespace), `migrate-job.yaml` (`--elioo.audit.migrate`, owner secret),
  `retention-cronjob.yaml` (`--elioo.audit.retention-run`, daily 03:30, owner secret,
  `concurrencyPolicy: Forbid`).
- Create `platform/audit/README.md`: what it stores and who reads it; every environment variable;
  run modes; how a service's topic is added (`AUDIT_TOPICS`, its topic file, the two user files);
  the database users' SQL; erasure (audit rows stay for `elioo.audit.retention`, the place a
  jurisdiction's rule is applied); Firebase systems (`AUDIT_CONSOLE_ENABLED=false`, run modes as
  one-off jobs); never routed by the gateway.
- Create `platform/audit/GO-LIVE.md`, in order: database volume encrypted by the platform and
  TLS to it; both users created; migrate job run; digest key in the secret store; an
  object-locked bucket for digests (recommended for production); topics and users applied; the
  overlay run with `AUDIT_CONSOLE_*`, `auditor` assigned to named people only; internal ingress
  only; retention CronJob scheduled; alerts on `audit.quarantine.records > 0`,
  `audit.chain.intact == 0` and a stale `audit.digest.last-written`; the smoke: sign in, search,
  export, verify.
- Modify `scripts/check-skill.sh`: a `platform` part (also run by `all`) that checks
  `platform/audit/{README.md,GO-LIVE.md,k8s/deployment.yaml}` exist and that `deployment.yaml`
  has `replicas: 1` and `type: Recreate`.

**Interfaces:**
- Consumes: the messaging plan's topic and user file conventions and its compose topic
  initialiser (reads every file in `strimzi/topics/`).

- [ ] **Step 1:** Add the `platform` part to `check-skill.sh`. Run `bash scripts/check-skill.sh platform`.
  Expected: `FAIL platform: …` for the missing files.
- [ ] **Step 2:** Write the files.
- [ ] **Step 3:** Run `kubectl apply --dry-run=client -f skills/elioo-java-style/platform/audit/k8s/`
  and, with the Strimzi CRDs available, on the new topic and user files; otherwise
  `yq eval '.' <file>` on each. Expected: every resource `created (dry run)` or parsed. Run
  `bash scripts/check-skill.sh all`. Expected: all `ok`.
- [ ] **Step 4: Commit**

```bash
git add skills/elioo-java-style/platform scripts/check-skill.sh
git commit -m "feat(audit): Strimzi topics and users, Kubernetes manifests, README and GO-LIVE" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

### Task 16: The demos audit appointments

**Files (both `demo/` and `demo-servlet/`, `services/appointment/`):**
- Create `appointment/application/port/out/dto/AppointmentAuditView.java` (`id`,
  `@AuditSubject UUID patientId`, `doctorId`, `startsAt`, `reason`, `status`),
  `appointment/application/mapper/AppointmentAuditViewMapper.java`,
  `appointment/application/port/out/AppointmentAuditPort.java`,
  `appointment/adapter/out/messaging/AppointmentAuditAdapter.java` (entity type `appointment`).
- Copy `core/audit/` from the kit (common and the demo's stack); add the ArchUnit rule from Task 2
  to the demo's `ArchitectureTest`.
- Modify `AppointmentPersistencePort` and its adapter: `findLiveByIdAndPatientForUpdate(UUID id,
  UUID patientId)` (base `findOwnedForUpdate`) and `findLiveByIdAndDoctorForUpdate(UUID id, UUID
  doctorId)` (a custom `select … for update` in the repository implementation beside the existing
  doctor read); servlet `Optional`, reactive `Mono`.
- Modify `AppointmentService`: `request` → `changed(null, view(saved), CREATED)`; `cancelOwn`,
  `accept`, `decline` read with the locking reads and record `changed(view(current), view(saved),
  AuditAction.of("CANCELLED" | "ACCEPTED" | "DECLINED"))`; `getForDoctor` becomes `@Transactional`
  and records `viewed(view(found), "VIEW_RECORD")`. The compare-and-set `changeStatus` stays.
- Modify `application.properties`: `elioo.audit.enabled=true` with its reason.
- Modify `CLAUDE.md`: a short `## Audit` section listing the audited entity (`appointment`:
  changes, subject the patient) and the sensitive read (a doctor's read of one appointment by id).
- Tests: `AppointmentServiceTest` (port calls in order); `integration/appointment/AppointmentAuditIntegrationTest.java`.

**Interfaces:**
- Consumes: Task 2 `AuditOutbox`, Task 3's port and adapter shape; base `findOwnedForUpdate`.

- [ ] **Step 1: Write the failing tests** (both demos):
  - `AppointmentServiceTest`: `requestAuditsCreated`, `acceptAuditsBeforeAndAfter`,
    `refusedAcceptAuditsNothing`, `doctorReadAuditsView`.
  - `AppointmentAuditIntegrationTest`: `auditsRequestAsCreated` (`subjectId` the patient's id);
    `auditsAcceptWithStatusBeforeAndAfter` (`changes` exactly `status`: `REQUESTED` →
    `CONFIRMED`); `auditsDoctorReadAsSensitive` (`VIEWED`, `VIEW_RECORD`, actor the doctor's
    subject); `doesNotAuditFailedRead` (another doctor's id → 404, no row);
    `noAuditRowWhenChangeRefused` (409 → no row); `auditBeforeFollowsCommitOrderUnderRace` (20
    rounds of a concurrent doctor accept and patient cancel on one `REQUESTED` appointment: for each
    appointment the audit rows in outbox `seq` order form a chain where each row's
    `changes.status.before` equals the previous row's `after`).
- [ ] **Step 2:** Run `./gradlew build` in `demo/` and in `demo-servlet/`. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `./gradlew build` in both demos. Expected: `BUILD SUCCESSFUL`, counts reported.
- [ ] **Step 5: Commit**

```bash
git add demo demo-servlet
git commit -m "feat(demo): appointment audits its changes and a doctor's read of one appointment" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

### Task 17: `build-audit.sh --up` and final verification

**Files:**
- Modify `scripts/build-audit.sh`: `--up [--demo servlet|reactive]` (default `servlet`) builds the
  audit image and the demo's image, then runs `tests/audit/up.sh`; log
  `build/audit-logs/up-<demo>.log`; prints `ok   audit --up (<demo>)`.
- Create `tests/audit/compose.yml`: `include:` the demo's `docker-compose.yml`,
  `platform/keycloak/compose.yml` and `platform/audit/compose.yml`; audit settings
  `AUDIT_TOPICS=appointment.audit.v1`, `AUDIT_DIGEST_DESTINATION=file:/var/lib/audit/digests`,
  console client `demo-audit`. Keycloak's issuer must be one URL that both the host and the audit
  container reach: the smoke calls it with `curl --resolve <kc-host>:<port>:127.0.0.1` at the
  address `platform/keycloak/compose.yml` publishes; when a name clash between included files
  appears, rename only in `platform/audit/compose.yml` and report any other clash.
- Create `tests/audit/up.sh`.

**Interfaces:**
- Consumes: everything above; the demo's token route (mock issuer) and endpoints; the Keycloak
  overlay's demo realm and `kcadm.sh` from the stock image.

Smoke steps, each printing `== <step>` and failing with `FAIL: <what>`:
1. Stack up; `actuator/health` UP for `appointment` and `audit`; the retention run mode exits 0.
2. `kcadm.sh` creates `audit-smoke` (role `auditor`) and `audit-nobody` (no role), both fully set
   up for the realm's User Profile.
3. As a patient and a doctor (mock issuer tokens): profiles, a booked appointment, the doctor
   accepts it and reads it by id.
4. Signs in to the console as `audit-smoke` through Keycloak's login form (cookie jar); within
   10 s a search by the patient's id shows `CREATED`, `ACCEPTED` with `REQUESTED` and `CONFIRMED`
   cells, and `VIEWED` with `VIEW_RECORD`.
5. The CSV export has the header row, the column row and 3 data rows; `POST /verify` reports intact;
   `POST /digests` then a download returns a signed digest.
6. Produces one record from `contract/activity-record-v1.json` to `gateway.activity.v1`; within
   10 s the Activity tab shows it with its masked route.
7. A search by `entity_type=console` shows the `SIGN_IN`, `SEARCH`, `EXPORT`, `VERIFY`,
   `DIGEST_WRITE` rows.
8. `audit-nobody` signs in and gets 403.

- [ ] **Step 1:** Write `tests/audit/up.sh` and `compose.yml`. Run `bash scripts/build-audit.sh --up`.
  Expected: FAIL at the first step not yet wired (report which).
- [ ] **Step 2:** Wire `--up` in `build-audit.sh` and fix what the smoke finds (in the task that
  owns the code; each fix with a failing test first).
- [ ] **Step 3:** Run `bash scripts/build-audit.sh --up` and `--up --demo reactive`. Expected:
  `ok   audit --up (servlet)` and `ok   audit --up (reactive)`.
- [ ] **Step 4: Final verification.** Run, and report each result with counts:
  `bash scripts/check-skill.sh all`; `bash scripts/build-sample.sh` full, `--kit-only`,
  `--functional`, `--up` (reactive) and full, `--kit-only`, `--up` with `--stack servlet`; every
  violation fixture under `tests/sample/violations/` on each stack it belongs to;
  `bash scripts/build-audit.sh`; `bash scripts/build-keycloak-overlay.sh`; `./gradlew build` in
  `demo/` and `demo-servlet/`. Expected: every line `ok` or `BUILD SUCCESSFUL`, no count lower than
  before Task 1.
- [ ] **Step 5: Commit**

```bash
git add scripts/build-audit.sh tests/audit
git commit -m "test(audit): --up smoke — console search, diff, CSV, verify, digest, activity, refusal" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

Then a whole-branch review.

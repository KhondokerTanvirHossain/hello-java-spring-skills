# Event messaging on Kafka (P50) implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Every elioo service, on either stack, publishes its data changes reliably through an
outbox and keeps copies of other services' data from compacted Kafka topics:
- kit support (`core/messaging/`) as an opt-in layer on both stacks;
- templates, guide §16, rules and P50;
- the setup to run Kafka (`platform/kafka/`: Strimzi for production, compose for development);
- both demos: `appointment` publishes `appointment.appointment.v1`, a new `reporting` service keeps
  a copy, and a smoke run proves the spec's §5.8 story.

**Architecture:**
- **Publishing:** a published entity gets a `version` publish counter that the kit's
  `update`/`updateOwned` increment in the same statement. The application service calls the
  slice's change port after the persistence write, in the same transaction. The port's adapter
  hands the public view to the kit's `OutboxWriter`, which inserts into `outbox_event` in the
  caller's transaction.
- **The relay:** one instance per service relays (a session advisory lock on a dedicated
  connection). It reads a batch by `seq`, sends it outside any transaction inside each row's stored
  trace context, and marks only the acknowledged prefix.
- **Consuming:** a listener in `adapter/in/messaging/` maps the record and calls an inbound use
  case. That calls a view port, whose persistence adapter applies one version-conditional upsert
  (kit `ViewSql`). The kit's error handler retries transient failures forever with the partition
  paused, and sends other failures to a dead-letter topic after 3 attempts.
- **Layout:** stack-neutral pieces live in `kit/common/messaging/`; per-stack pieces (writer, store,
  lock, relay, republish) in `kit/<stack>/messaging/`. A service copies them only when it uses
  messaging.

**Tech Stack:** Spring Boot 4.1.3 (WebFlux + R2DBC, Spring MVC + Spring Data JDBC), Spring Kafka
and kafka-clients at the versions Boot manages (verified in Task 1), Jackson 3 (`JsonMapper`),
Micrometer Tracing over the OpenTelemetry bridge (telemetry kit, P42/P43), Testcontainers 2.0.5
(`testcontainers-kafka` with `apache/kafka`, `testcontainers-postgresql`), Strimzi 1.x, kafbat
`kafka-ui`, `mikefarah/yq` 4.x, Java 25, Gradle 9.9.2. The harness is `scripts/build-sample.sh`.

**Spec:** `docs/superpowers/specs/2026-12-04-messaging-design.md`, approved 2026-12-04. Read all of it
first. Section numbers in this plan refer to it; "§N" alone means `skills/elioo-java-style/guide/NN-*.md`.
`S` below is `skills/elioo-java-style`.

**Runs after** two plans on the same branch, whose results this plan relies on and names in each
task's Interfaces block:
- **"kit foundations"**: P36–P40, the roles claim path, `findByIdForUpdate`/`findOwnedForUpdate`,
  Idempotency-Key and the cached client. Most relied on: P38, under which a failure to get a
  connection or open a transaction answers `DATABASE_ERROR` on both stacks.
- **"telemetry kit"**: P42/P43, i.e. the OTel bridge, OTLP export, `userId` as a baggage remote and
  correlation field, and `Trace-Id` from `traceparent`.

Before Task 1, read their committed results on the branch: `decisions.md` P36–P43, and `core/` on
both stacks.

## Global Constraints

**The event (spec §5.1)**
- Topic `<service>.<entity>.v<n>` (`patient.patient.v1`), owned by the producing service.
- Key: the entity id as UUID text.
- Value: JSON with exactly the fields `id`, `version`, `change`, `occurredAt` and `data`.
- `version`: the entity's version after this change, strictly increasing per entity.
- `change`: `CREATED`, `UPDATED`, `DELETED`, or an entity-specific word documented per topic
  (`CANCELLED`, `RESCHEDULED`).
- `data`: the entity's public view, a record per topic version (`PatientChangedV1`), never the
  table's shape. It is `null` on `DELETED`. Adding an optional field is not a breaking change; any
  other change to `data` is a new topic version (`v2`), published alongside `v1`.
- Headers: CloudEvents attributes in Kafka binary mode, plus the request's `traceparent` and
  `baggage`:
  - `ce_specversion=1.0`;
  - `ce_id`: a UUID per event;
  - `ce_type=<service>.<entity>.<change>`;
  - `ce_source=/<service>`;
  - `ce_time`;
  - `content-type: application/json`.
- Deletion is a `DELETED` event, then a tombstone (the key with a null value). A soft delete
  publishes `DELETED` the same way.
- Domain events go through the same outbox with the same headers, to their own topic
  `<service>.<event>.v<n>`, not compacted, kept 7 days.

**Versions (spec §5.2)**
- `version bigint not null default 1` on a published entity.
- It is a publish counter, not optimistic locking: no expected version, no 409, no ETag.
- Every write path increments it in the same statement; the insert starts it at 1.

**Outbox and relay (spec §5.3)**
- Table `outbox_event` in the service's schema with these columns:
  - `seq bigserial`;
  - `id uuid`;
  - `topic text`;
  - `event_key text`;
  - `headers jsonb`;
  - `payload jsonb`, null for a tombstone;
  - `created_at timestamptz`;
  - `published_at timestamptz null`.
- Only one instance relays at a time. It holds a session-level `pg_try_advisory_lock(<lock id>)` on
  one dedicated connection outside the pool.
- Each round, every 200 ms:
  1. Read up to 500 unpublished rows `order by seq`.
  2. Send them in that order, outside any transaction.
  3. In a short transaction, mark `published_at` on only the unbroken run of acknowledged rows from
     the start of the batch.
- No transaction or pooled connection is held during Kafka I/O. On the reactive stack, sends never
  run on an event-loop thread.
- Producer settings:
  - `acks=all`;
  - idempotence on;
  - `max.in.flight.requests.per.connection=5`;
  - compression `zstd`;
  - key and value as strings;
  - `max.block.ms` 5 s;
  - `delivery.timeout.ms` 30 s;
  - `request.timeout.ms` 20 s. The spec does not set this one: Kafka 4 refuses a delivery timeout
    shorter than `linger.ms` plus `request.timeout.ms`, which default to 5 ms and 30 s.
- Published rows are deleted after 7 days.
- Republish: `--elioo.messaging.republish=<topic>` writes every live entity of that topic to the
  outbox as `UPDATED` at its current version, then exits.

**Consuming (spec §5.4)**
- The view table is `<entity>_view`, holding only the fields the consumer uses, plus
  `source_version bigint` and `deleted boolean`. Its id is the owner's id, and it has no audit
  columns.
- One listener group per consumer, with group id `spring.application.name`.
- Apply an event with one conditional upsert, of the form
  `… on conflict (id) do update set … where <view>.source_version < excluded.source_version`.
- `DELETED` sets `deleted = true`, clears the data columns and keeps the version. A tombstone
  deletes the row only `where deleted = true`.
- Offsets are committed only after the write commits.
- A partition's records are processed one at a time, in order, on both stacks.
- On the reactive stack the listener is a plain method that calls `block()`. This is allowed only
  in `adapter/in/messaging/` listener classes; `Mono`-returning listeners are never used.

**Errors (spec §5.4)**
- Database or other dependency unavailable: retry in place, backing off from 1 s to 60 s, without
  limit. The partition pauses.
- Anything else: 3 attempts, then the dead-letter topic `<consumer-service>.dlt.<source-topic>`,
  on the same partition number. The record carries the error class in a header and never the
  exception-message or stack-trace headers.

**Tracing, logging and metrics (spec §5.5)**
- The outbox row stores the request's `traceparent` and `baggage`. The relay's producer span has
  that stored context as its parent, so the consumer's log lines carry the original `traceId` and
  `userId`.
- Log lines name topic, partition, offset, key and event id. They never contain the payload, and
  never an exception message beyond what D17 allows.
- Metrics:
  - `elioo.outbox.backlog` (rows) and `elioo.outbox.oldest.age` (seconds);
  - `elioo.outbox.send.failures`;
  - `elioo.outbox.relay.leader` (0/1);
  - `elioo.messaging.dead.letters` (tag `topic` = the source topic);
  - `elioo.messaging.paused.partitions`;
  - `elioo.messaging.retries` (tag `kind` = `transient` or `poison`);
  - consumer lag comes from Kafka Exporter.

**Topics and cluster (spec §5.7)**
- Data topics: `cleanup.policy=compact`, `min.insync.replicas=2`, 6 partitions, 3 replicas,
  `delete.retention.ms=604800000` (7 days).
- Domain-event topics: `cleanup.policy=delete`, `retention.ms=604800000`.
- Dead-letter topics: `cleanup.policy=delete`, `retention.ms=1209600000` (14 days), 6 partitions.
- Cluster defaults: `default.replication.factor=3`, `min.insync.replicas=2`,
  `auto.create.topics.enable=false`.
- One-node environments override every topic to `replicas: 1` and `min.insync.replicas: 1`.
- Services never create topics: `spring.kafka.admin.auto-create=false` and consumer
  `allow.auto.create.topics=false`.

**Opt-in**
- A service without messaging carries none of it. The kit's messaging pieces live in `kit/common/messaging/`,
  `kit/<stack>/messaging/` and `templates/<layer>/messaging/`, and are copied only by a service
  that publishes or consumes.
- In such a service, `elioo.messaging.enabled` (`MESSAGING_ENABLED`, default `false`) switches the
  Kafka I/O on: the relay and listener start-up. Without it the outbox still fills, so a local run
  without Kafka loses nothing.

**Other**
- All fixed skill decisions hold: §4/§5 layering, §7 logging (D17, P32), §8 errors, §9 pool rule,
  P33, the rule tags and D20.
- Never write an employer, company, client or office product name into any file.
- Commits end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.
- Work on the branch the two earlier plans used. No push.

## Review Focus

1. **Producer config refused at start-up.** With `delivery.timeout.ms=30000` and Kafka 4's
   defaults (`linger.ms` 5, `request.timeout.ms` 30000), the producer throws `ConfigException` on
   its first use. Expected: the relay's producer is created and sends, because the kit sets
   `request.timeout.ms=20000` (Task 6, `producerStartsWithTheKitTimeouts`).
2. **The relay's lock connection killed by the server** (`pg_terminate_backend`, a Postgres
   restart) while the process lives on. Expected: that instance stops relaying on its next round
   and the other takes over, so two instances never relay at once (Task 5,
   `terminatedLockConnectionLosesLeadership`).
3. **A `DELETED` event for an id the consumer has never seen** (a rebuild, a new consumer).
   Expected: a deleted marker row is written, a later older `UPDATED` does not bring it back, and
   the tombstone removes it (Task 7, `deletedForUnknownIdLeavesAMarker`).
4. **A record that fails on a constraint, not an outage** (an `AppException(CONFLICT)` from the
   view adapter). Expected: dead-lettered after 3 attempts, never retried forever with its
   partition stuck (Task 8, `constraintViolationIsPoisonNotTransient`).
5. **Replaying a dead letter into a compacted data topic.** The replayed old record becomes the
   newest offset of its key, so a rebuild would restore stale state. Expected: `dlt-replay.sh`
   refuses a compacted source topic unless `--key` and `--yes` are given, and prints the republish
   alternative (Task 13, check `dlt_replay_refuses_compacted_without_key`; Task 18's smoke
   asserts the refusal).

---

### Task 1: P50, versions pinned, ArchUnit and Checkstyle rules

**Files:**
- Modify `S/decisions.md`. Add `## P50 Event messaging on Kafka` with:
  - `Status: accepted`, `Decided: 2026-12-04`, `Proposed: 2026-12-04`;
  - `Evidence`, `Today`, `Change`, `Cost`, `Lean: accept`, in the existing entry format;
  - `Guide section: 4, 5, 9, 10, 12, 16`;
  - `Spec:` the spec path;
  - a `Versions:` line naming each value Step 1 finds.

  Set `## Next id:` to `P51` unless it is already higher (P47–P49 belong to other plans).
- Modify `S/kit/common/gradle/libs.versions.toml`: add the library
  `testcontainers-kafka = { module = "org.testcontainers:testcontainers-kafka", version.ref = "testcontainers" }`
  under "Both stacks". No `spring-kafka` version: Boot manages it. Keep §2's catalog block
  verbatim in `S/guide/02-gradle.md`.
- Modify both `S/kit/<stack>/src/test/java/{{rootPath}}/ArchitectureTest.java`. Add four rules, and
  a class-Javadoc paragraph stating that `outbox_event` has no entity class (the kit writes it with
  SQL) and that `*_view` tables are copies (§16):
  - `kafka_producers_only_in_core_messaging`: no class outside `{{root}}.core.messaging..` depends
    on `org.springframework.kafka.core..` or `org.apache.kafka.clients.producer..`. Because:
    "a data change reaches Kafka only through the outbox (P50)".
  - `kafka_types_only_in_core_and_inbound_messaging`: no class outside `{{root}}.core.messaging..`
    and `..adapter.in.messaging..` depends on `org.springframework.kafka..` or `org.apache.kafka..`.
  - `kafka_listeners_return_void`: methods annotated with
    `"org.springframework.kafka.annotation.KafkaListener"` (by name, so the rule compiles without
    Kafka) have raw return type `void`. Because: "a Mono-returning listener processes a
    partition's records concurrently (P50)".
  - `view_entities_are_copies`: classes named `*ViewEntity` reside in
    `..adapter.out.persistence.entity..` and are not assignable to `{{root}}.core.base.BaseEntity`.
    Because: "a copy has the owner's id and no audit columns (P50)".
- Modify `S/kit/reactive/config/checkstyle/checkstyle.xml`:
  - split the blocking `Regexp` into one with `id="blockCall"` (format `\.block\s*\(`) and one with
    `id="otherBlockingCalls"` (the rest of today's pattern), both with today's message;
  - add a `SuppressionSingleFilter` at `Checker` level with `id="blockCall"` and
    `files="[\\/]adapter[\\/]in[\\/]messaging[\\/][A-Za-z0-9]+Listener\.java$"`.
- Create the violation fixtures, each with `files/` and an `EXPECT` (the rule, then the class):
  - `tests/sample/violations/common/view_entities_are_copies/`: a
    `vitalsign/adapter/out/persistence/entity/VitalSignViewEntity.java` that implements
    `BaseEntity`.
  - `tests/sample/violations/reactive/checkstyle_block_outside_listener/`: a
    `vitalsign/adapter/in/messaging/VitalSignEventMapper.java` calling `Mono.just(1).block()`.
    EXPECT `Blocking call in a reactive service`, then `VitalSignEventMapper`.

- [ ] **Step 1: Pin the versions.** Run
  `curl -s https://repo1.maven.org/maven2/org/springframework/boot/spring-boot-dependencies/4.1.3/spring-boot-dependencies-4.1.3.pom | grep -E '<(spring-kafka|kafka)\.version>'`.
  Expected: two lines, spring-kafka 4.x and kafka 4.x. Use these as they are; never override
  Boot's version. Then pick and record:
  - `apache/kafka`: the Docker Hub tag equal to that kafka version, or else the newest patch of
    that minor;
  - Strimzi: the newest `1.x` release at least two weeks old
    (`gh release list -R strimzi/strimzi-kafka-operator`);
  - `ghcr.io/kafbat/kafka-ui`: the newest `v1.x` at least two weeks old;
  - `mikefarah/yq`: the newest `4.x` at least two weeks old.

  Write all six into P50's `Versions:` line.
- [ ] **Step 2:** Write the two fixtures, then run
  `bash scripts/build-sample.sh --violation view_entities_are_copies` and
  `bash scripts/build-sample.sh --violation checkstyle_block_outside_listener`.
  Expected: `FAIL sample: violation …: build passed (the rule did not fire)`.
- [ ] **Step 3:** Make the changes above.
- [ ] **Step 4:** Run `view_entities_are_copies` on both stacks and the checkstyle fixture on
  reactive. Expected: `ok   sample --violation …` three times. Run every existing
  `checkstyle_block_*` fixture. Expected: ok, so the split rule still fires everywhere else.
- [ ] **Step 5:** Run `bash scripts/check-skill.sh all`, `bash scripts/build-sample.sh` and
  `bash scripts/build-sample.sh --stack servlet`. Expected: every part `ok`, and both builds `ok`
  with test counts unchanged.
- [ ] **Step 6:** Commit `feat(skill): P50 event messaging — versions, ArchUnit and Checkstyle rules`, its message ending with the line `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

### Task 2: The publish counter in the base layer (both stacks)

**Files:**
- Create `S/kit/common/src/main/java/{{rootPath}}/core/base/PublishedEntity.java`, and add it to
  `KIT_COMMON_FILES` in `scripts/check-skill.sh`.
- Modify `S/kit/reactive/src/main/java/{{rootPath}}/core/base/BaseRepositoryCustomImpl.java` and
  `S/kit/servlet/src/main/java/{{rootPath}}/core/base/BaseRepositoryCustomImpl.java` (`toUpdate`,
  `updateMatching`).
- Test: in both stacks' `src/integrationTest/java/{{rootPath}}/integration/base/`:
  - create `PublishedProbeEntity.java`, `PublishedProbeRepository.java` and
    `PublishedProbeRepositoryImpl.java`, on the same pattern as the `Probe*` files;
  - add a `@Nested` `PublishCounter` class to `BaseRepositoryIntegrationTest.java`;
  - the test creates and drops `published_probe`, which has the probe's columns plus
    `version bigint NOT NULL DEFAULT 1`.

**Interfaces (Produces):**

```java
/** An entity whose changes are published (GUIDE §9, §16, P50): `version` is a publish counter, not @Version. */
public interface PublishedEntity extends BaseEntity {
    Long getVersion();
    void setVersion(Long version);
}
```

Behaviour of `update`/`updateOwned` for a `PublishedEntity`:
- a `version` key is `FIELD_INVALID`, and then nothing is written;
- every UPDATE also sets `version = version + 1` in the same statement;
- the row read back carries the new version.

Entities that are not published are unchanged.

- [ ] **Step 1: Write the failing tests** (both stacks, in `PublishCounter`):
  - `insertStartsAtOne`;
  - `updateIncrementsVersion` (two updates → 3);
  - `softDeleteIncrementsVersion`;
  - `versionIsNotAFieldKey` (`FIELD_INVALID` naming `version`, row unchanged);
  - `concurrentUpdatesGetDistinctVersions`: two updates of one row at once end at versions {2, 3},
    one each. Servlet: two threads, each in its own `TransactionTemplate`. Reactive:
    `Mono.zip` of two `update`s, each under `TransactionalOperator`.
- [ ] **Step 2:** Run `bash scripts/build-sample.sh --kit-only` on both stacks. Expected: fail.
- [ ] **Step 3:** Implement. Servlet: add the assignment `"version" = "version" + 1`, with the
  column quoted from the mapping, to the `JdbcClient` UPDATE. Reactive: render the increment
  through Spring Data Relational's SQL expression support if `Update.set` renders it as an
  expression; otherwise build the published entity's UPDATE with `DatabaseClient` from the mapping,
  as the servlet stack builds its UPDATE. The tests decide.
- [ ] **Step 4:** Run `--kit-only` on both stacks and the full sample on both. Expected: ok.
- [ ] **Step 5:** Commit `feat(kit): PublishedEntity — version incremented by every update (P50)`, its message ending with the line `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

### Task 3: The messaging layer: shared values, plumbing and the harness

**Files:**
- Create in `S/kit/common/messaging/src/main/java/{{rootPath}}/core/messaging/`:
  `ChangeType.java`, `TopicName.java`, `EventEnvelope.java`, `InvalidEventException.java`,
  `CloudEventHeaders.java`, `OutboxEvent.java`, `OutboxEventFactory.java`, `OutboxRow.java`,
  `Backlog.java`, `RoundResult.java`, `MessagingProperties.java`, `TransientFailures.java` and
  `ViewSql.java`.
- Create `S/kit/common/messaging/src/main/resources/db/changelog/create-outbox-event-table.sql`:
  - the spec's columns, with `seq` as primary key and `id` unique;
  - `topic`, `event_key`, `headers` and `created_at` NOT NULL;
  - partial index `idx_outbox_event_unpublished (seq) WHERE published_at IS NULL`;
  - partial index `idx_outbox_event_published (published_at) WHERE published_at IS NOT NULL`;
  - `COMMENT ON` stating it is an exception to §10 (P50);
  - `--rollback DROP TABLE {{schema}}.outbox_event;`.
- Create `S/kit/common/messaging/src/main/resources/messaging.properties`. Every line comes from an
  environment variable with a stated default and its reason, as in today's `application.properties`:
  - `elioo.messaging.enabled=${MESSAGING_ENABLED:false}` and
    `spring.kafka.listener.auto-startup=${MESSAGING_ENABLED:false}`;
  - `elioo.messaging.outbox-table={{schema}}.outbox_event`;
  - `elioo.messaging.relay.*`: the defaults below;
  - `spring.kafka.bootstrap-servers=${KAFKA_BOOTSTRAP_SERVERS:localhost:9092}`;
  - `spring.kafka.admin.auto-create=false`;
  - producer settings: acks `all`, `zstd`, String serializers, and `spring.kafka.producer.properties.*`
    for idempotence, max in-flight 5, `max.block.ms=5000`, `delivery.timeout.ms=30000` and
    `request.timeout.ms=20000`;
  - consumer settings: `group-id=${spring.application.name}`, `auto-offset-reset=earliest`,
    `enable-auto-commit=false`, String deserializers and `allow.auto.create.topics=false`;
  - `spring.kafka.listener.ack-mode=record`;
  - `spring.kafka.template.observation-enabled=true` and
    `spring.kafka.listener.observation-enabled=true`.

  The file sets no SASL or TLS properties: production sets them through `SPRING_KAFKA_*`
  environment variables (Task 13, `GO-LIVE.md`).
- Create `S/kit/common/messaging/gradle/messaging.gradle`:
  `dependencies { implementation 'org.springframework.kafka:spring-kafka'; integrationTestImplementation libs.testcontainers.kafka }`.
  It is applied by the service build.
- Tests: in `S/kit/common/messaging/src/test/java/{{rootPath}}/core/messaging/`:
  `ChangeTypeTest`, `TopicNameTest`, `EventEnvelopeTest`, `OutboxEventFactoryTest`,
  `MessagingPropertiesTest`, `TransientFailuresTest` and `ViewSqlTest`.
- Modify `scripts/build-sample.sh`:
  - add the modifier `--messaging`, allowed with the default mode, `--kit-only` and `--violation`.
    The log becomes `<stack>-<mode>-messaging.log`, and the ok line says `<mode>+messaging`;
  - with the modifier, lay down `kit/common/messaging/` then `kit/<stack>/messaging/` with the
    `messaging/` prefix stripped and the usual destinations (`gradle/*` goes to `$OUT/gradle/`);
  - then append `apply from: rootProject.file('gradle/messaging.gradle')` to `$SVC/build.gradle`
    and `spring.config.import=classpath:messaging.properties` to the service's
    `application.properties`;
  - then append to the master changelog an include of `db/changelog/create-outbox-event-table.sql`;
  - without the modifier, every `messaging/` path is skipped;
  - a violation fixture holding a file named `MESSAGING` turns the modifier on by itself.
- Modify `scripts/check-skill.sh`: add `KIT_COMMON_MESSAGING_FILES`, `KIT_REACTIVE_MESSAGING_FILES`
  and `KIT_SERVLET_MESSAGING_FILES`, checked like the others, and add the messaging SQL folder to
  the changeset `find`.
- Modify `S/kit/README.md`:
  - a "What goes where" row with `common/messaging/**`, `reactive/messaging/**` and
    `servlet/messaging/**`. It says: copied only by a service that publishes or consumes, to the
    same paths without `messaging/`, plus the three appends above, §16;
  - a "Since P50" line.
- Create the violation fixtures, each with `MESSAGING`, `files/` and `EXPECT`:
  - `tests/sample/violations/common/kafka_producers_only_in_core_messaging/`: a
    `vitalsign/application/service/VitalSignDirectSender.java` holding a `KafkaTemplate`;
  - `tests/sample/violations/common/kafka_types_only_in_core_and_inbound_messaging/`: a
    `vitalsign/adapter/in/controller/VitalSignRecordPeek.java` using `ConsumerRecord`;
  - `tests/sample/violations/common/kafka_listeners_return_void/`: a
    `vitalsign/adapter/in/messaging/VitalSignMonoListener.java` whose `@KafkaListener` method
    returns `Mono<Void>`. On servlet, its `Object` return type has the same effect.

**Interfaces (Produces):**

```java
public final class ChangeType {                      // a value: entity-specific words allowed
    public static final ChangeType CREATED, UPDATED, DELETED;
    public static ChangeType of(String value);       // ^[A-Z][A-Z_]{1,31}$, else IllegalArgumentException
    public String value();
    public boolean isDeleted();
}
public record TopicName(String service, String entity, int version) {
    public static TopicName parse(String topic);     // ^[a-z][a-z0-9-]*\.[a-z][a-z0-9-]*\.v[1-9][0-9]*$
    public String value();
    public static String deadLetter(String consumerService, String sourceTopic);   // "<consumer>.dlt.<source>"
    public static String sourceOfDeadLetter(String deadLetterTopic);
}
public record EventEnvelope<T>(UUID id, long version, String change, Instant occurredAt, T data) {
    /** InvalidEventException on unreadable JSON, a missing id/version/change/occurredAt,
     *  version < 1, or null data on a change other than DELETED. */
    public static <T> EventEnvelope<T> read(JsonMapper mapper, String json, Class<T> dataType);
}
public class InvalidEventException extends RuntimeException {
    public InvalidEventException(String reason);     // reason names the field, never a value
}
public final class CloudEventHeaders {               // constants: SPEC_VERSION="ce_specversion", ID="ce_id", TYPE="ce_type",
}                                                    // SOURCE="ce_source", TIME="ce_time", CONTENT_TYPE="content-type",
                                                     // TRACEPARENT="traceparent", BAGGAGE="baggage"
public record OutboxEvent(UUID id, String topic, String key, Map<String, String> headers, String payload) {}  // payload null = tombstone
public final class OutboxEventFactory {
    public OutboxEventFactory(JsonMapper mapper, Clock clock, String serviceName, Supplier<Map<String, String>> traceHeaders);
    /** One event; for DELETED two: the DELETED envelope (data null), then the tombstone. */
    public List<OutboxEvent> eventsFor(String topic, UUID key, ChangeType change, long version, Object data);
}
public record OutboxRow(long seq, UUID id, String topic, String key, Map<String, String> headers, String payload) {}
public record Backlog(long rows, Duration oldestAge) {}
public record RoundResult(boolean leader, int read, int sent, boolean failed) {}
@ConfigurationProperties("elioo.messaging") @Validated
public record MessagingProperties(boolean enabled, @NotBlank @Pattern(regexp = "^[a-z_][a-z0-9_]*\\.outbox_event$") String outboxTable,
                                  @Valid @NotNull Relay relay, String republish) {
    public record Relay(boolean enabled, @NotNull Duration interval /*200ms, >= 50ms*/, @Min(1) @Max(5000) int batchSize /*500*/,
                        Long lockId /*null = derived*/, @NotNull Duration retention /*7d*/, @NotNull Duration housekeepingInterval /*1h*/) {}
    public long lockId(String serviceName);          // relay.lockId, else CRC32 of "elioo.outbox." + serviceName
    public boolean republishing();                   // republish is not blank
}
public final class TransientFailures {
    /** True when the cause chain holds a TransientDataAccessException, DataAccessResourceFailureException,
     *  CannotCreateTransactionException, or an AppException with DATABASE_ERROR or DOWNSTREAM_UNAVAILABLE. */
    public static boolean isTransient(Throwable failure);
}
public final class ViewSql {                         // table "schema.name", columns snake_case; both checked, else IllegalArgumentException
    public static String upsert(String table, List<String> dataColumns);
    public static String markDeleted(String table, List<String> dataColumns);
    public static String removeTombstoned(String table);
}
```

The SQL that `ViewSql` returns. The spec pins it, and the named parameters are the column names,
which `JdbcClient` and `DatabaseClient` both bind:

```sql
-- upsert
INSERT INTO <table> AS v (id, <c1>, …, source_version, deleted) VALUES (:id, :<c1>, …, :source_version, false)
ON CONFLICT (id) DO UPDATE SET <c1> = EXCLUDED.<c1>, …, source_version = EXCLUDED.source_version, deleted = false
WHERE v.source_version < EXCLUDED.source_version
-- markDeleted
INSERT INTO <table> AS v (id, source_version, deleted) VALUES (:id, :source_version, true)
ON CONFLICT (id) DO UPDATE SET <c1> = NULL, …, source_version = EXCLUDED.source_version, deleted = true
WHERE v.source_version < EXCLUDED.source_version
-- removeTombstoned
DELETE FROM <table> WHERE id = :id AND deleted = true
```

**Interfaces (Consumes):** the kit foundations plan's P38 (`DATABASE_ERROR` for connection and
transaction failures), which `TransientFailures` relies on.

- [ ] **Step 1: Write the failing tests:**
  - `ChangeTypeTest`: `builtInsAreConstants`, `entityWordAccepted` (`CANCELLED`),
    `lowercaseRefused`, `deletedIsDeleted`.
  - `TopicNameTest`: `parsesServiceEntityVersion` (`patient.patient.v1` → `patient`, `patient`, 1);
    `refusesV0AndUppercase`;
    `deadLetterName` (`reporting`, `appointment.appointment.v1` →
    `reporting.dlt.appointment.appointment.v1`); `sourceOfDeadLetterInverts`.
  - `EventEnvelopeTest`:
    - `readsTheSpecExample` (the JSON of spec §5.1, with fixed values);
    - `unreadableJsonIsInvalidEvent`;
    - `missingVersionIsInvalidEvent`;
    - `nullDataAllowedOnlyOnDeleted`;
    - `invalidEventMessageCarriesNoPayloadValue`: a value `"secret-name"` in the bad JSON is
      absent from the message.
  - `OutboxEventFactoryTest`:
    - `createdHasEnvelopeAndHeaders`. The payload's fields are exactly `id`, `version`, `change`,
      `occurredAt` and `data`; `occurredAt` is the clock's ISO instant. The headers are
      `ce_specversion=1.0`, a UUID `ce_id` equal to the event id,
      `ce_type=patient.patient.CREATED`, `ce_source=/patient`, `ce_time`,
      `content-type=application/json`, and the supplier's `traceparent`/`baggage`.
    - `deletedGivesEnvelopeThenTombstone`: two events, the second with payload null and the same
      key.
    - `noTraceContextNoTraceHeaders`.
  - `MessagingPropertiesTest`:
    - `defaults` (200 ms, 500, 7 d, 1 h);
    - `lockIdIsStablePerService`: the same name gives the same id, and two names give different
      ids;
    - `configuredLockIdWins`;
    - `batchSizeAbove5000Refused`;
    - `outboxTableMustNameOutboxEvent`.
  - `TransientFailuresTest`: true for `QueryTimeoutException`, a `DataAccessResourceFailureException`
    wrapped twice, and `AppException(DATABASE_ERROR)`. False for `InvalidEventException`,
    `AppException(CONFLICT)`, `DataIntegrityViolationException` and `IllegalArgumentException`.
  - `ViewSqlTest`: `upsertIsTheConditionalUpsert` and `markDeletedClearsDataKeepsVersion`
    (string equality with the SQL above for `s.v` and `[a, b]`);
    `removeTombstonedOnlyDeleted`; `refusesAnIdentifierWithQuotesOrSpaces`.
- [ ] **Step 2:** Write the three Kafka fixtures. Run
  `bash scripts/build-sample.sh --kit-only --messaging`. Expected: compile failure (no classes yet).
- [ ] **Step 3:** Implement the classes, the changeset, the properties, `messaging.gradle`, the harness
  modifier, the check-skill lists and the kit README row. Messaging-layer Java uses no
  `STACK_TYPES` pattern: `check-skill.sh kit` scans `kit/common/messaging/`.
- [ ] **Step 4:** Run `--kit-only --messaging` on both stacks. Expected:
  `ok   sample kit-only+messaging (…)`. Run the three Kafka fixtures on both stacks. Expected: ok.
  Run `bash scripts/check-skill.sh all`, and `--kit-only` without the modifier on both stacks.
  Expected: ok, with no messaging file in `build/sample`
  (`find build/sample -path '*core/messaging*' | wc -l` → `0`).
- [ ] **Step 5:** Commit `feat(kit): messaging layer — event values, outbox changeset, harness --messaging`, its message ending with the line `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

### Task 4: `OutboxWriter` and trace capture (both stacks)

**Files:**
- Create `S/kit/common/messaging/src/main/java/{{rootPath}}/core/messaging/TraceContextCodec.java`.
- Create `S/kit/reactive/messaging/src/main/java/{{rootPath}}/core/messaging/OutboxWriter.java` and
  `MessagingConfig.java`; the servlet pair under `S/kit/servlet/messaging/...`.
- Create `S/kit/<stack>/messaging/src/integrationTest/java/{{rootPath}}/integration/messaging/`
  on both stacks:
  - `AbstractMessagingIntegrationTest.java`. It extends `AbstractIntegrationTest`, runs a singleton
    `org.testcontainers.kafka.KafkaContainer("apache/kafka:<Task 1 tag>")` with
    `KAFKA_AUTO_CREATE_TOPICS_ENABLE=false`, and registers `spring.kafka.bootstrap-servers` and
    `elioo.messaging.enabled=true`. Its helper `ensureTopic(String name, boolean compacted)` creates
    6 partitions through `AdminClient`, and `consumeAll(String topic, Duration)` returns
    `List<ConsumerRecord<String, String>>`.
  - `OutboxWriterIntegrationTest.java`.

**Interfaces (Produces):**

```java
public final class TraceContextCodec {
    public TraceContextCodec(io.micrometer.tracing.Tracer tracer, io.micrometer.tracing.propagation.Propagator propagator);
    public Map<String, String> capture();                       // traceparent and baggage of the current context; empty when none
    public AutoCloseable openStored(Map<String, String> stored); // Task 6 implements it; here it throws UnsupportedOperationException
}
// reactive
public final class OutboxWriter {
    /** Inserts the event(s) in the caller's transaction; IllegalStateException("OutboxWriter needs the caller's transaction") without one. */
    public Mono<Void> write(String topic, UUID key, ChangeType change, long version, Object data);
}
// servlet
public final class OutboxWriter {
    public void write(String topic, UUID key, ChangeType change, long version, Object data);
}
```

- Both writers insert with `CAST(:headers AS jsonb)` and `CAST(:payload AS jsonb)`.
- Reactive: the transaction check is `TransactionSynchronizationManager.forCurrentTransaction()`
  plus `isActualTransactionActive()`. The trace is captured inside `Mono.deferContextual`, with the
  thread-locals restored from the Reactor context by `ContextSnapshotFactory`, as
  `core/logging/ContextPropagationConfig` does for the MDC.
- Servlet: the check is `TransactionSynchronizationManager.isActualTransactionActive()`.
- `MessagingConfig` (`@Configuration @EnableConfigurationProperties(MessagingProperties.class)`)
  provides `OutboxEventFactory`, `TraceContextCodec` and `OutboxWriter`. It grows in Tasks 6–10.

**Interfaces (Consumes):** the telemetry kit (P42/P43). It provides the `Tracer` and `Propagator`
beans, and `userId` as a baggage remote field (`management.tracing.baggage.remote-fields`), so
`capture()` includes it.

- [ ] **Step 1: Write the failing tests** (both stacks):
  - `writesInTheCallersTransaction`: the row is visible after the `@Transactional` test method
    commits, and none of its columns is empty except `published_at`.
  - `rollbackRemovesTheEvent`: write, then fail the transaction; zero rows.
  - `refusesOutsideATransaction`: `IllegalStateException` with the message above.
  - `deletedWritesTwoRowsInOrder`: the tombstone's `seq` is greater, and its `payload` IS NULL.
  - `headersCarryTheRequestsTraceAndUserId`: inside a span with baggage `userId=u-42`, the stored
    `headers` carry `traceparent` with that trace id and `baggage` containing `userId=u-42`.
- [ ] **Step 2:** Run `--kit-only --messaging` on both stacks. Expected: fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `--kit-only --messaging` on both stacks. Expected: ok.
- [ ] **Step 5:** Commit `feat(kit): OutboxWriter in the caller's transaction, with the request's trace`, its message ending with the line `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

### Task 5: `OutboxStore` and `RelayLock`, the relay's leadership (both stacks)

**Files:**
- Create `S/kit/<stack>/messaging/src/main/java/{{rootPath}}/core/messaging/OutboxStore.java` and
  `RelayLock.java` on both stacks.
- Test: `S/kit/<stack>/messaging/src/integrationTest/java/{{rootPath}}/integration/messaging/RelayLockIntegrationTest.java`
  and `OutboxStoreIntegrationTest.java`, both stacks.

**Interfaces (Produces):**

```java
// reactive
public final class RelayLock {
    public RelayLock(io.r2dbc.spi.ConnectionFactory unpooled, long lockId);
    public Mono<Boolean> holdOrTry();   // validates a held connection (REMOTE) first; on failure drops it and tries again
    public Mono<Void> release();
    public boolean held();
}
public final class OutboxStore {
    public OutboxStore(DatabaseClient db, TransactionalOperator tx, String outboxTable, Clock clock);
    public Flux<OutboxRow> unpublished(int limit);                 // ORDER BY seq, no transaction
    public Mono<Long> markPublished(List<Long> seqs);              // one short transaction
    public Mono<Long> deletePublishedBefore(Instant cutoff, int limit);
    public Mono<Backlog> backlog();
}
// servlet: the same names; RelayLock(javax.sql.DataSource unpooled, long lockId) with boolean holdOrTry(), void release();
// OutboxStore(JdbcClient, TransactionTemplate, String outboxTable, Clock) returning List / long / Backlog.
```

- The lock connection is never one of the pool's connections:
  - reactive: the pool's own factory (`ConnectionPool#unwrap()`), with one `Connection` opened and
    kept;
  - servlet: a `SimpleDriverDataSource` built from `spring.datasource.url`/`username`/`password`,
    with one `Connection` kept, checked with `isValid(1)`.
- `holdOrTry` runs `SELECT pg_try_advisory_lock(:id)` on that connection.

- [ ] **Step 1: Write the failing tests** (both stacks):
  - `onlyOneHolds`: A true, B false.
  - `releaseLetsTheOtherTakeOver`.
  - `closedLeaderConnectionFreesTheLock`: close A's connection; B's next `holdOrTry` is true.
  - `terminatedLockConnectionLosesLeadership` (Review Focus 2): `pg_terminate_backend(pid)` on A's
    lock connection from a test session. A's next `holdOrTry` either reacquires (B not yet trying)
    or answers false while B holds; `A.held() && B.held()` is never true. Assert across 20
    alternating calls.
  - `lockIsNotAPoolConnection`: `pg_stat_activity` shows the lock connection's
    `application_name`/pid outside the pool's set. Servlet: Hikari's active plus idle count is
    unchanged by `holdOrTry`.
  - store: `unpublishedInSeqOrderUpToLimit`, `markPublishedOnlyNamedSeqs`,
    `deletePublishedBeforeKeepsUnpublishedAndRecent`, `backlogCountsAndAges`.
- [ ] **Step 2:** Run `--kit-only --messaging` on both stacks. Expected: fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `--kit-only --messaging` on both stacks. Expected: ok.
- [ ] **Step 5:** Commit `feat(kit): relay leadership on a dedicated advisory-lock connection`, its message ending with the line `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

### Task 6: `OutboxRelay`: rounds, order, prefix marking, producer (both stacks)

**Files:**
- Create `S/kit/common/messaging/src/main/java/{{rootPath}}/core/messaging/OutboxSender.java` and
  `OutboxMetrics.java`, and implement `TraceContextCodec.openStored`.
- Create `S/kit/<stack>/messaging/src/main/java/{{rootPath}}/core/messaging/OutboxRelay.java` on both
  stacks, and wire it in `MessagingConfig`:
  - `@ConditionalOnProperty("elioo.messaging.enabled")` and `relay.enabled`;
  - not started when `republishing()`.
- Test: `S/kit/<stack>/messaging/src/integrationTest/java/{{rootPath}}/integration/messaging/`
  `OutboxRelayIntegrationTest.java` and `KafkaOutageIntegrationTest.java` (its own `KafkaContainer`,
  paused and unpaused through Docker), both stacks.

**Interfaces (Produces):**

```java
public final class OutboxSender {
    public OutboxSender(KafkaOperations<String, String> kafka, TraceContextCodec trace);
    /** Sends one row: ce_* and content-type headers copied from the row; traceparent/baggage NOT copied but
     *  restored as the current context (openStored) around kafka.send, so the template's producer observation
     *  takes the stored context as its parent. A tombstone sends a null value. */
    public CompletableFuture<SendResult<String, String>> send(OutboxRow row);
}
public final class OutboxMetrics {   // registers the elioo.outbox.* meters of Global Constraints
    public OutboxMetrics(MeterRegistry registry);
    public void leader(boolean held); public void sendFailed(); public void backlog(Backlog backlog);
}
// reactive: public Mono<RoundResult> round();  servlet: public RoundResult round();  plus SmartLifecycle start/stop
```

**Each round:**
1. Call `holdOrTry`. Not the leader: `RoundResult(false, 0, 0, false)`.
2. Read `unpublished(batchSize)`.
3. Issue every send in `seq` order without waiting for each acknowledgement, then read the results
   in order.
4. At the first failure: count it, log WARN (topic, key, event id, seq and the error class), and
   stop.
5. `markPublished` the acknowledged prefix.

Housekeeping runs every `housekeepingInterval`: it deletes published rows older than `retention`,
in chunks of 10 000, and refreshes the backlog gauges.
- Reactive: the sends are issued on `Schedulers.newSingle("elioo-outbox-relay")` through
  `publishOn`. The results are read with `Mono.fromFuture`, so nothing blocks.
- Servlet: a single platform thread named `elioo-outbox-relay`. Results are read with
  `future.get(35, SECONDS)`.

`stop()` releases the lock.

**Interfaces (Consumes):** Tasks 3–5. The telemetry kit's `Tracer` supports
`tracer.traceContextBuilder()`, `currentTraceContext().newScope(TraceContext)` and
`createBaggageInScope`, which `openStored` uses. `openStored` builds the context from the stored
W3C `traceparent` and opens each stored baggage entry in scope. A row with no stored context sends
in a new trace.

- [ ] **Step 1: Write the failing tests** (both stacks; topics made with `ensureTopic`):
  - `sendsInCommitOrderPerKey`: 5 transactions for key K (versions 1..5) interleaved with key L.
    Per key, the consumed versions ascend.
  - `onlyTheLeaderSends`: two relays on one database; after 10 rounds each row is sent once, by
    the leader. The other's results are `leader=false`.
  - `followerTakesOverWhenTheLeaderStops`.
  - `sendFailingMidBatchMarksOnlyThePrefix`. A delegating `KafkaOperations` fails the 3rd future of
    a batch of 5. After the round, rows 1–2 are published and 3–5 are not. After the next round,
    the topic's last record per key is its highest version.
  - `noTransactionDuringSends`: inside the delegating template's `send`, a separate JDBC session
    counts `pg_stat_activity` rows in state `idle in transaction%` for the test database. It is 0.
  - `kafkaDownThenUp` (`KafkaOutageIntegrationTest`). With Kafka paused:
    - writes still commit;
    - each round ends within 6 s;
    - `elioo.outbox.send.failures` rises;
    - nothing is marked.

    After unpause, every row is sent in order and the backlog is 0.
  - reactive only: `sendsNeverOnAReactorThread`. A test `ProducerInterceptor` records
    `Thread.currentThread().getName()`; every name starts with `elioo-outbox-relay`.
  - `producerStartsWithTheKitTimeouts` (Review Focus 1): the context starts with
    `messaging.properties`' producer settings and one send succeeds.
  - `housekeepingDeletesOnlyOldPublishedRows`: with a fixed `Clock`, rows published 8 days ago go,
    and rows published 6 days ago and unpublished rows stay.
  - `backlogGaugesReportRowsAndAge`.
- [ ] **Step 2:** Run `--kit-only --messaging` on both stacks. Expected: fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `--kit-only --messaging` on both stacks. Expected: ok.
- [ ] **Step 5:** Commit `feat(kit): OutboxRelay — ordered sends outside transactions, prefix marking`, its message ending with the line `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

### Task 7: Consuming: listener container and conditional upserts (both stacks)

**Files:**
- Test only (the container settings come from Task 3's `messaging.properties`). In both stacks'
  `S/kit/<stack>/messaging/src/integrationTest/java/{{rootPath}}/integration/messaging/`:
  - `ProbeViewListener.java`: `@KafkaListener(topics = "kit.probe.v1")`. A plain `void` method
    that maps with `EventEnvelope.read` and writes with `ViewSql` through `JdbcClient`, or on the
    reactive stack through `DatabaseClient` followed by `.block()`. It records the thread and a
    per-call counter.
  - `ListenerIntegrationTest.java`.
  - The test creates and drops `{{schema}}.probe_view`:
    - `id uuid PRIMARY KEY`, `label text`;
    - `source_version bigint NOT NULL`, `deleted boolean NOT NULL DEFAULT false`;
    - `CHECK (label IS NULL OR label <> 'forbidden')`.

- [ ] **Step 1: Write the failing tests** (both stacks; records produced with a test `KafkaTemplate`
  to `kit.probe.v1`):
  - `newerVersionIsApplied`, `olderVersionIsIgnored`, `duplicateIsIgnored`.
  - `twoEventsOfOneKeyAtOnceEndAtTheHigher`: the upserts for v2 and v3 run at once (two threads,
    or `Mono.zip`); the row ends at v3, under 20 repetitions.
  - `deletedThenOlderUpdatedStaysDeleted`.
  - `deletedForUnknownIdLeavesAMarker` (Review Focus 3): a marker row with `deleted = true` and the
    version. Then an older `UPDATED` → still deleted. Then the tombstone → no row.
  - `tombstoneNeverRemovesALiveRow`.
  - `recordsOfAPartitionAreAppliedInOrder`: 50 records of one key, versions 1..50; the listener
    saw them in ascending order.
  - `offsetCommittedOnlyAfterTheWrite`. The listener holds a latch inside the write; until it is
    released, the group's committed offset (`AdminClient.listConsumerGroupOffsets`) has not
    advanced past the record.
  - `resentAfterCrashLeavesTheViewUnchanged`. The relay sends, and `markPublished` is made to fail
    once (a delegating `OutboxStore` in a test config). The next round sends again; the topic holds
    duplicates; the view row and its version are the same as after the first send.
  - reactive only: `listenerRunsOnAContainerThreadNotAReactorThread`.
    `Schedulers.isInNonBlockingThread()` is false inside the listener, and the thread name does not
    start with `reactor-` or `parallel-`.
- [ ] **Step 2:** Run `--kit-only --messaging` on both stacks. Expected: the tests run; each failure names a container setting
  that Step 3 fixes. If none fails, Step 3 changes nothing and the tests are the proof.
- [ ] **Step 3:** Fix whatever the tests show in `messaging.properties` and `MessagingConfig`; the
  listener settings stay those of Global Constraints.
- [ ] **Step 4:** Run `--kit-only --messaging` on both stacks. Expected: ok.
- [ ] **Step 5:** Commit `test(kit): listener ordering and version-conditional upserts on both stacks`, its message ending with the line `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

### Task 8: Errors and dead letters (common)

**Files:**
- Create `S/kit/common/messaging/src/main/java/{{rootPath}}/core/messaging/DeadLetters.java` and
  `MessagingErrorConfig.java`. These are common: Spring Kafka is not a stack type.
- Test: `S/kit/<stack>/messaging/src/integrationTest/java/{{rootPath}}/integration/messaging/ListenerErrorsIntegrationTest.java`,
  on both stacks.

**Interfaces (Produces):**

```java
public final class DeadLetters {
    /** DefaultErrorHandler(recoverer, backOffFunction, ContainerPausingBackOffHandler):
     *  transient (TransientFailures) -> ExponentialBackOff 1 s x2, max interval 60 s, never STOP;
     *  otherwise -> FixedBackOff(1000, 2) (3 attempts), then the recoverer. */
    public static DefaultErrorHandler errorHandler(KafkaOperations<String, String> template, String consumerService,
                                                   ListenerContainerPauseService pauses, MeterRegistry registry);
}
```

- The recoverer sends to `TopicName.deadLetter(consumerService, record.topic())` on
  `record.partition()`.
- It excludes `HeadersToAdd.EX_MSG`, `EX_STACKTRACE`, `KEY_EX_MSG` and `KEY_EX_STACKTRACE`, and
  keeps the exception class headers.
- It counts `elioo.messaging.dead.letters{topic=<source>}`, and logs ERROR with topic, partition,
  offset, key, event id (`ce_id`) and the error class.
- A transient retry counts `elioo.messaging.retries{kind=transient}` and logs WARN once per record
  when it starts pausing.
- `elioo.messaging.paused.partitions` gauges the pause service's paused partitions.
- `MessagingErrorConfig` provides the `CommonErrorHandler` bean that Boot's listener container
  factory picks up.

- [ ] **Step 1: Write the failing tests** (both stacks; the dead-letter topic is made by
  `ensureTopic`; `ProbeViewListener` from Task 7):
  - `poisonRecordReachesTheDeadLetterTopicAfterThreeAttempts`. Malformed JSON gives:
    - exactly 3 listener calls;
    - a record on `<service>.dlt.kit.probe.v1`, same partition;
    - header `KafkaHeaders.DLT_EXCEPTION_FQCN` naming `InvalidEventException`;
    - no `KafkaHeaders.DLT_EXCEPTION_MESSAGE` or `DLT_EXCEPTION_STACKTRACE` header.

    The next record of that partition is applied.
  - `contractViolationIsPoison`: valid JSON without `version` is dead-lettered.
  - `constraintViolationIsPoisonNotTransient` (Review Focus 4): `label = "forbidden"` is
    dead-lettered after 3 attempts, and the partition moves on.
  - `databaseDownPausesAndRecovers`. Pause the Postgres container for 8 s (`dockerClient.pauseContainerCmd`),
    produce one record, unpause. Result:
    - the record is applied;
    - the dead-letter topic is empty;
    - `elioo.messaging.paused.partitions` was ≥ 1 during the outage;
    - `elioo.messaging.retries{kind=transient}` > 0.
  - `deadLetterCounterCounts`.
- [ ] **Step 2:** Run `--kit-only --messaging` on both stacks. Expected: fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `--kit-only --messaging` on both stacks. Expected: ok.
- [ ] **Step 5:** Commit `feat(kit): transient retries pause the partition; poison records go to dead letters`, its message ending with the line `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

### Task 9: Tracing from request to consumer (both stacks)

**Files:**
- Test: `S/kit/<stack>/messaging/src/integrationTest/java/{{rootPath}}/integration/messaging/MessagingTracingIntegrationTest.java`,
  on both stacks. It overrides `management.tracing.enabled=true` and sampling `1.0`, with export
  off.
- Modify `OutboxSender`/`TraceContextCodec` only as the tests require.

**Interfaces (Consumes):** the telemetry kit's MDC correlation (`traceId`, `userId`) and baggage
remote field `userId`.

- [ ] **Step 1: Write the failing tests:**
  - `consumerLogLineCarriesTheRequestsTraceAndUser`. Inside a started span with baggage
    `userId=u-42`, the test writes an event in a transaction; the relay sends; `ProbeViewListener`
    records `MDC.getCopyOfContextMap()`. Expected:
    - its `traceId` equals the span's;
    - its `userId` is `u-42`;
    - the record's `traceparent` carries that trace id and a span id different from the request
      span's.
  - `rowWithoutStoredContextStartsANewTrace`. A row written with no current span sends, and the
    consumer's `traceId` is non-empty.
  - `consumerLogLinesNameIdsNeverThePayload`: captured log events for the record contain topic,
    partition, offset, key and `ce_id`, and not the `label` value.
- [ ] **Step 2:** Run `--kit-only --messaging` on both stacks. Expected: fail if the producer
  observation does not parent on the scoped context.
- [ ] **Step 3:** Implement the fix. If the template's observation ignores the scoped
  `TraceContext`, open a child span of the stored context around the send instead; the trace id
  stays the request's.
- [ ] **Step 4:** Run `--kit-only --messaging` on both stacks. Expected: ok.
- [ ] **Step 5:** Commit `feat(kit): the consumer continues the request's trace and userId`, its message ending with the line `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

### Task 10: Republish run mode (both stacks)

**Files:**
- Create `S/kit/<stack>/messaging/src/main/java/{{rootPath}}/core/messaging/Republisher.java` and
  `RepublishRunner.java` on both stacks, and wire them in `MessagingConfig`.
- Test: `RepublishIntegrationTest.java` on both stacks. Its test `Republisher` pages the
  `published_probe` table from Task 2; the test copies that table's DDL.
- Test: `S/kit/<stack>/messaging/src/test/java/{{rootPath}}/core/messaging/RepublishRunnerTest.java`.

**Interfaces (Produces):**

```java
// reactive
public interface Republisher {
    String topic();
    /** Writes every live entity of topic() to the outbox as UPDATED at its current version, page by page,
     *  each page in its own transaction; emits the count. */
    Mono<Long> republishAll();
}
// servlet: String topic(); long republishAll();
public final class RepublishRunner implements ApplicationRunner {
    public RepublishRunner(MessagingProperties properties, List<Republisher> republishers,
                           ConfigurableApplicationContext context, IntConsumer exit);   // exit = System::exit in production
}
```

When `republishing()`:
- run the matching republisher;
- log INFO `Republished: topic={}, count={}`;
- exit with `SpringApplication.exit(context, () -> 0)`.

An unknown topic logs ERROR and exits with 2. The message names the topic and the known topics.
In republish mode the relay is not started (Task 6), and listeners do not start
(`autoStartup` false).

- [ ] **Step 1: Write the failing tests:**
  - `republishWritesEveryLiveEntityOnce`: 3 live rows and 1 soft-deleted → 3 outbox rows with
    `UPDATED` and their current versions.
  - `unknownTopicExitsWith2NamingKnownTopics`.
  - `noRepublishDoesNothing`.
  - `relayAndListenersDoNotStartInRepublishMode`.
- [ ] **Step 2:** Run `--kit-only --messaging` on both stacks. Expected: fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `--kit-only --messaging` on both stacks. Expected: ok.
- [ ] **Step 5:** Commit `feat(kit): republish as a run mode of the service`, its message ending with the line `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

### Task 11: Templates for publishing and consuming, proven in the sample

**Files:**
- Create in `S/templates/common/messaging/`:
  - `main/adapter/out/messaging/{{Feature}}ChangedV1.java`: record
    `({{featureCamel}}Id, {{ownerCamel}}Id, String type)`, `// FILL: only what consumers need`,
    and `static {{Feature}}ChangedV1 of({{Feature}})`.
  - `main/adapter/in/messaging/dto/{{Source}}ChangedV1.java`: the consumer's copy of the wire
    record.
  - `main/application/port/in/dto/request/Apply{{Source}}ChangeRequestDto.java`:
    `(UUID id, long version, boolean deleted, UUID {{ownerCamel}}Id, String type)`.
  - `main/domain/{{Source}}View.java`: `create(id, version, {{ownerCamel}}Id, type)` refuses a null
    id or a version < 1 with `AppException(FIELD_INVALID)`; plus `restore(…)`.
  - `main/adapter/out/persistence/entity/{{Source}}ViewEntity.java`: `@Table`, no `BaseEntity`,
    with `source_version` and `deleted`.
  - `resources/db/changelog/create-{{source-kebab}}-view-table.sql`:
    `{{schema}}.{{source_table}}_view` with nullable data columns,
    `CHECK (deleted OR (<data columns> IS NOT NULL))`, `COMMENT ON` naming the §10 exception, and
    `--rollback`.
  - `resources/db/changelog/messaging-include.yaml`: the view changeset only.
  - `test/adapter/out/messaging/{{Feature}}ChangedV1ContractTest.java` and
    `test-resources/contracts/{{service}}.{{feature}}.v1.json`.
  - `test/domain/{{Source}}ViewTest.java`.
- Create in `S/templates/<stack>/messaging/` (both stacks; `<Repo>` is `R2dbc` or `Jdbc`):
  - `main/application/port/out/{{Feature}}ChangePort.java`;
  - `main/adapter/out/messaging/{{Feature}}ChangeAdapter.java`;
  - `main/application/port/in/Apply{{Source}}ChangeUseCase.java`;
  - `main/application/service/Apply{{Source}}ChangeService.java`;
  - `main/application/port/out/{{Source}}ViewPort.java`;
  - `main/adapter/in/messaging/{{Source}}ChangeListener.java`;
  - `main/adapter/out/persistence/{{Source}}ViewPersistenceAdapter.java`;
  - `main/adapter/out/persistence/repository/{{Source}}View<Repo>Repository.java`,
    `…RepositoryCustom.java` and `…RepositoryImpl.java`;
  - `test/application/service/Apply{{Source}}ChangeServiceTest.java`;
  - `integrationTest/{{Feature}}OutboxIntegrationTest.java`;
  - `integrationTest/{{Source}}ChangeListenerIntegrationTest.java`.
- Create `tests/sample/messaging/apply.sh`. It edits the rendered plain slice into a published one,
  with anchored `perl -0pi` substitutions; any anchor missing exits 1, naming it:
  - `VitalSign`: `version` field, `create` sets `1L`, `restore` takes it;
  - `VitalSignEntity`: `implements OwnedEntity, PublishedEntity` with `@Column("version") Long version`;
  - the mapper: passes `entity.getVersion()`;
  - `create-vital-sign-table.sql`: `version bigint NOT NULL DEFAULT 1`;
  - `VitalSignService.create`: injects `VitalSignChangePort` and calls it after the persistence
    write;
  - `VitalSignServiceTest`: mocks the port and verifies the call.
- Modify `tests/sample/values.env`: `Source=VitalSign`, `source=vitalsign`, `sourceCamel=vitalSign`,
  `source_table=vital_sign`, `source-kebab=vital-sign`, `sourceTopic=meds.vitalsign.v1`.
- Modify `scripts/build-sample.sh`. In `--messaging` mode (not kit-only):
  - lay down `templates/{common,<stack>}/messaging/` like the plain templates;
  - add the destination `test-resources/*` → `$SVC/src/test/resources/`;
  - append `messaging-include.yaml` to the master after the plain includes;
  - run `tests/sample/messaging/apply.sh` in `$OUT`.
- Modify `scripts/check-skill.sh`:
  - `TEMPLATE_COMMON_MESSAGING_FILES`, `TEMPLATE_REACTIVE_MESSAGING_FILES` and
    `TEMPLATE_SERVLET_MESSAGING_FILES`;
  - the hygiene import-order `gsub`s for `{{Source}}`, `{{source}}` and `{{sourceCamel}}`.
- Modify `S/templates/README.md`:
  - the new placeholders (`{{Source}}`, `{{source}}`, `{{sourceCamel}}`, `{{source_table}}`,
    `{{source-kebab}}`, `{{sourceTopic}}`);
  - a "Messaging" subsection: the files, what they expect (the kit's messaging layer and a
    `PublishedEntity`), the edits to existing files that apply.sh makes, and that republish has no
    template (§16).

**Interfaces (Produces)** (reactive shown; servlet returns `void`):

```java
public interface {{Feature}}ChangePort { Mono<Void> changed({{Feature}} {{featureCamel}}, ChangeType change); }
// {{Feature}}ChangeAdapter: TOPIC = "{{service}}.{{feature}}.v1";
//   outboxWriter.write(TOPIC, x.getId(), change, x.getVersion(), change.isDeleted() ? null : {{Feature}}ChangedV1.of(x))
public interface Apply{{Source}}ChangeUseCase {
    Mono<Void> apply(Apply{{Source}}ChangeRequestDto change);   // deleted -> port.markDeleted, else port.upsert
    Mono<Void> removeTombstoned(UUID id);
}
public interface {{Source}}ViewPort {
    Mono<Boolean> upsert({{Source}}View view);                  // false = older or duplicate, ignored
    Mono<Boolean> markDeleted(UUID id, long version);
    Mono<Boolean> removeTombstoned(UUID id);
    Mono<{{Source}}View> findLiveById(UUID id);                 // deleted = false
}
// {{Source}}ChangeListener: @KafkaListener(topics = TOPIC) void on(ConsumerRecord<String, String> record).
//   Null value: useCase.removeTombstoned(id); otherwise EventEnvelope.read(…, {{Source}}ChangedV1.class), map to the
//   request DTO, then useCase.apply(…). Reactive: .block() (the scoped exception). Logs DEBUG with topic, partition,
//   offset, key, ce_id. A key that is not a UUID is InvalidEventException.
```

- [ ] **Step 1: Write the failing template tests:**
  - `{{Feature}}OutboxIntegrationTest`:
    - `publishesChangeInSameTransaction`: POST create → one outbox row, topic
      `{{service}}.{{feature}}.v1`, key the id, version 1, change `CREATED`;
    - `nothingPublishedWhenTheUseCaseRollsBack`: a `@Primary` test port calls the real adapter,
      then errors → no entity row and no outbox row.
  - `{{Source}}ChangeListenerIntegrationTest`: `appliesNewer`, `ignoresOlder`,
    `deletedThenTombstoneRemovesTheRow`, `malformedGoesToDeadLetter`.
  - `Apply{{Source}}ChangeServiceTest`: `deletedMarks`, `otherwiseUpserts`, `invalidVersionRefused`.
  - `{{Feature}}ChangedV1ContractTest`: `writesTheCheckedInExample` (JSON tree equal to the file)
    and `consumerReadsTheCheckedInExample`.
  - `{{Source}}ViewTest`: the boundaries of `create`.
- [ ] **Step 2:** Run `bash scripts/build-sample.sh --messaging`. Expected: fail (the templates are
  incomplete).
- [ ] **Step 3:** Write the templates, apply.sh, values and harness changes. The reactive listener's
  `.block()` passes Checkstyle through Task 1's suppression.
- [ ] **Step 4:** Run `--messaging` on both stacks, the plain full build on both stacks, and
  `--functional`. Expected: ok, with the plain builds' counts unchanged. Run
  `bash scripts/check-skill.sh all`. Expected: ok.
- [ ] **Step 5:** Commit `feat(skill): messaging templates — change port, public view, listener, view`, its message ending with the line `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

### Task 12: Guide §16, §4, §5, §9, §10, §12, RULES, SKILL.md and checks

**Files:**
- Create `S/guide/16-messaging.md` with heading `## 16. Messaging`, then these subsections:
  - `### When to use it`: the spec §1 rule, and "no request/reply over Kafka".
  - `### The event`: §5.1 and the contract tests.
  - `### Publishing`: `PublishedEntity` and `version`; the change port called by the service after
    the write; `OutboxWriter`; the relay; enabling messaging in a service, with the three appends of
    Task 3; republish, with a `Republisher` example in both stacks' shape.
  - `### Consuming`: the view table, the hexagon path, `ViewSql`, DELETED and tombstones, order, and
    the reactive `block()` exception.
  - `### Errors and dead letters`: when to use `dlt-replay.sh` and when to republish.
  - `### Rebuilding a copy`: the README steps.
  - `### Tracing, logs and metrics`.
  - `### Running Kafka`: points to `platform/kafka/`.
  - `### Tests`.
  - `### Reactive` and `### Servlet`.
  - `### Rules`. These lines, in this order:
    - **Enforced** Kafka producer types only in `core.messaging`: a data change reaches Kafka only
      through the outbox (`ArchitectureTest.kafka_producers_only_in_core_messaging`). (accepted: P50)
    - **Enforced** Kafka types only in `core.messaging` and `adapter.in.messaging`, and every
      `@KafkaListener` method returns `void` (`kafka_types_only_in_core_and_inbound_messaging`,
      `kafka_listeners_return_void`). (accepted: P50)
    - **Enforced (kit)** `OutboxWriter` writes only in the caller's transaction.
    - **Convention** Every use case that writes a published entity calls its change port after the
      persistence write, in the same `@Transactional` method, and has a
      `publishesChangeInSameTransaction` and a rollback test.
    - **Enforced (kit)** A `PublishedEntity`'s `version` is incremented by every `update` and
      `updateOwned` and is never a field key.
    - **Convention** Topic `<service>.<entity>.v<n>`, keyed by the entity id, carrying the full
      public view (a record per topic version, never the table's shape); a breaking change is a new
      topic version.
    - **Convention** A consumer applies an event only with the version-conditional write
      (`ViewSql`); `DELETED` keeps a marker; a tombstone deletes only `deleted = true` rows.
    - **Convention** Topics are declared in the system's `strimzi/topics/` and never created by a
      service.
    - **Convention** No payload, personal or health data in keys, headers, logs or topic names: log
      topic, partition, offset, key and event id.
    - **Convention** No request/reply over Kafka; a copy never decides what needs the owner's latest
      state.
    - **Enforced** [reactive] `.block()` only in `adapter/in/messaging/*Listener.java`, on the
      container's thread (Checkstyle `blockCall` suppression; violation fixture
      `checkstyle_block_outside_listener`).
    - **Convention** `outbox_event` and `*_view` tables are the stated exceptions to §10's table
      rules (`view_entities_are_copies`).
    - **Enforced (kit)** Transient failures retry forever with the partition paused; others go to
      `<consumer>.dlt.<source>` after 3 attempts, without the exception-message or stack-trace
      headers.
- Modify `S/guide/04-package-layout.md`:
  - the tree gains `core/messaging/` and, in the example slice, `adapter/in/messaging/` and
    `adapter/out/messaging/`;
  - the `core/event/` row's "Never there" becomes "Contracts with other services: those are Kafka
    events through the outbox (§16)";
  - add rows for `core/messaging/`, `adapter/out/messaging/{{Feature}}ChangeAdapter.java` plus
    `{{Feature}}ChangedV1.java`, and `adapter/in/messaging/{{Source}}ChangeListener.java` plus
    `dto/`.
- Modify `S/guide/09-persistence.md`:
  - a `### Published entities` subsection: the `version` column, publish counter not optimistic
    locking, `PublishedEntity`, the increment in `update`/`updateOwned`, carried by the domain
    object, nothing exposed to clients;
  - its rule line;
  - one sentence pointing to §16 for `outbox_event` and `*_view`.
- Modify `S/guide/05-naming-and-dependencies.md` and `S/guide/12-build-and-ship.md`: the two
  reactive `.block()` rule lines gain "except `.block()` in an `adapter/in/messaging/*Listener`
  (§16)".
- Modify `S/guide/10-liquibase.md`: the tables rule gains "(exceptions: `outbox_event` and `*_view`, §16)".
- Regenerate `S/RULES.md` with `python3 scripts/rules-index.py > S/RULES.md`.
- Modify `S/SKILL.md`:
  - `description:` gains "publishing events to Kafka or keeping a copy of another service's data";
  - the guide list ends at `16-messaging.md`, and "Files next to this one" gains `platform/`;
  - job 2 adds "§16 when the slice publishes or keeps a copy";
  - "Reading the guide" adds §16 to the sections with stack subsections;
  - the `[reactive]` Never line gains the listener exception;
  - a Never line: "a data change sent to Kafka outside the outbox, a topic created by a service, or
    request/reply over Kafka (§16)";
  - it stays at 200 lines or fewer, joining short lines without dropping a required phrase.
- Modify `scripts/check-skill.sh`:
  - `GUIDE_HEADINGS` gains `## 16. Messaging`, and the message says 17 (§0–§16);
  - the rules loop becomes `$(seq 1 13) 15 16`;
  - the §16 phrases are
    `OutboxWriter|outbox_event|pg_try_advisory_lock|source_version|ON CONFLICT|deleted = true|tombstone|.dlt.|block()|adapter/in/messaging|publishesChangeInSameTransaction|republish|platform/kafka|request/reply`;
  - the §4 phrases add `adapter/in/messaging`, and the §9 phrases add `PublishedEntity`;
  - the skill phrases add `16-messaging.md`.
- Modify `README.md`: the layout gains `platform/kafka/` and the demos' `reporting`, plus P50 and
  the new harness modes. Modify `tests/sample/README.md`: the `--messaging` modifier.

- [ ] **Step 1:** Make the check-skill changes. Run `bash scripts/check-skill.sh guide skill`.
  Expected: FAIL naming §16 and `16-messaging.md`.
- [ ] **Step 2:** Write §16 and the other guide edits, regenerate RULES.md, and edit SKILL.md and
  the READMEs.
- [ ] **Step 3:** Run `bash scripts/check-skill.sh all`. Expected: all `ok`, and
  `wc -l < S/SKILL.md` ≤ 200.
- [ ] **Step 4:** Commit `docs(skill): guide §16 messaging; §4, §5, §9, §10, §12; RULES; SKILL.md`, its message ending with the line `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

### Task 13: `platform/kafka/`: Strimzi, compose, UI, replay

**Files** (all under `S/platform/kafka/`):
- `strimzi/kafka.yaml`: a `Kafka` and a `KafkaNodePool` (the API version the Task 1 Strimzi
  release's CRDs serve), with:
  - KRaft, and pool `roles: [controller, broker]`, `replicas: 3`, persistent-claim JBOD with
    `kraftMetadata: shared`;
  - Kafka `version` as in Task 1;
  - listener `tls` on 9093, internal, `tls: true`, `authentication: scram-sha-512`;
  - `authorization: simple`;
  - config `default.replication.factor: 3`, `min.insync.replicas: 2`,
    `auto.create.topics.enable: false`, and offsets/transaction-state RF 3, ISR 2;
  - `entityOperator` with topic and user operators;
  - `metricsConfig` from `strimzi/metrics/kafka-metrics.yaml`;
  - `kafkaExporter: {topicRegex: ".*", groupRegex: ".*"}`;
  - whatever node-pool/KRaft annotations that Strimzi release requires, checked against its CRDs
    and docs.
- `strimzi/metrics/kafka-metrics.yaml`: a ConfigMap with JMX exporter rules for the brokers.
- `strimzi/topics/appointment.appointment.v1.yaml`: data topic (values per Global Constraints).
- `strimzi/topics/reporting.dlt.appointment.appointment.v1.yaml`: dead-letter topic.
- `strimzi/topics/appointment.reminder-due.v1.yaml`: a domain-event example, commented as an
  example only.
- `strimzi/users/appointment.yaml`: `KafkaUser` with `scram-sha-512` and ACLs: Write and Describe on
  topic `appointment.` prefix.
- `strimzi/users/reporting.yaml`: ACLs Read and Describe on `appointment.appointment.v1`; Read on
  group `reporting`; Write and Describe on prefix `reporting.dlt.`.
- `strimzi/users/kafka-ui.yaml`: Read and Describe on all topics and groups, nothing else.
- `strimzi/kafka-ui.yaml`: a `Deployment`, `Service` (ClusterIP, internal) and `ConfigMap` for
  `ghcr.io/kafbat/kafka-ui:<Task 1 tag>`, with `KAFKA_CLUSTERS_0_READONLY=true`, SCRAM from the
  `kafka-ui` user's Secret, and no Ingress.
- `strimzi/kustomization.yaml`: production, listing all of the above.
- `strimzi/one-node/kustomization.yaml`: `resources: [..]` plus patches:
  - pool `replicas: 1`;
  - cluster defaults RF 1 and ISR 1;
  - every `KafkaTopic` gets JSON6902 `replace /spec/replicas 1` and
    `add /spec/config/min.insync.replicas 1`.
- `compose.yml`:
  - `kafka`: `apache/kafka:<Task 1 tag>`, one KRaft node, PLAINTEXT `kafka:9092`, EXTERNAL
    `localhost:${KAFKA_PORT:-9094}`, `KAFKA_AUTO_CREATE_TOPICS_ENABLE=false`, RF/ISR 1, and a
    healthcheck with `kafka-broker-api-versions.sh`.
  - `kafka-topics-render`: `mikefarah/yq:<tag>`, which runs `compose/render-topics.sh` over
    `./strimzi/topics` into a shared volume.
  - `kafka-topics`: `apache/kafka`, which runs `compose/create-topics.sh` after both are done.
  - `kafka-ui`: `${KAFKA_UI_PORT:-8085}`.
- `compose/render-topics.sh`: one line per `KafkaTopic`: `name partitions key=value,…`, with
  `replicas` and `min.insync.replicas` overridden to 1.
- `compose/create-topics.sh`: `kafka-topics.sh --create --if-not-exists` per line, with
  `--config` for each pair.
- `dlt-replay.sh <dead-letter-topic> [--key <id>] [--yes] [--bootstrap <host:port>]`:
  - it reads the DLT with `kafka-console-consumer.sh` (`print.key`, `print.headers`) and writes to
    `TopicName.sourceOfDeadLetter` with `kafka-console-producer.sh` (`parse.key`,
    `parse.headers`);
  - if the source topic's `cleanup.policy` (`kafka-configs.sh --describe`) is `compact` and
    `--key` plus `--yes` are not both given, it exits 2, printing the republish alternative;
  - with `--key`, it replays only that key's newest dead letter.
- `check-manifests.sh`: `kubectl kustomize strimzi` and `kubectl kustomize strimzi/one-node` when
  `kubectl` exists, then `kubeconform -strict` with the Strimzi CRD schemas when `kubeconform`
  exists; otherwise it prints `skipped: <tool> not installed`.
- `README.md`. It covers:
  - what runs where;
  - the topic table: name, owner, kind, partitions, retention, and the `data` fields per topic,
    with health data listed and the change words `CREATED`/`CONFIRMED`/`DECLINED`/`CANCELLED` for
    `appointment.appointment.v1`;
  - adding a topic, a user and a consumer;
  - the rebuild steps (stop, `TRUNCATE <view>`,
    `kafka-consumer-groups.sh --reset-offsets --to-earliest --execute`, start);
  - replay versus republish;
  - the erasure delays (7 d outbox, 7 d tombstones, 7 d domain events, 14 d dead letters);
  - the versions pinned in Task 1.
- `GO-LIVE.md`, as a checklist:
  - install the operator (Task 1 version);
  - apply `strimzi/`;
  - wire each service's Secret: `SPRING_KAFKA_SECURITY_PROTOCOL=SASL_SSL`,
    `SPRING_KAFKA_PROPERTIES_SASL_MECHANISM=SCRAM-SHA-512`,
    `SPRING_KAFKA_PROPERTIES_SASL_JAAS_CONFIG` from the user Secret's `sasl.jaas.config`,
    `SPRING_KAFKA_PROPERTIES_SSL_TRUSTSTORE_TYPE=PEM` and the cluster CA `ca.crt` as
    `SPRING_KAFKA_PROPERTIES_SSL_TRUSTSTORE_LOCATION`;
  - check `kafka-topics.sh --describe` for RF 3 and ISR 2;
  - check the UI (read-only) and the metrics/lag;
  - run the smoke.
- Modify `scripts/check-skill.sh`: add part `platform` and include it in `all`. It checks:
  - every file above exists;
  - every `strimzi/topics/*.yaml` names `spec.topicName` equal to `metadata.name`;
  - data topics have `cleanup.policy: compact`, `partitions: 6`, `replicas: 3`,
    `min.insync.replicas: 2` and `delete.retention.ms: 604800000`;
  - `.dlt.` topics have `cleanup.policy: delete`, `retention.ms: 1209600000` and `partitions: 6`;
  - `kafka.yaml` has `auto.create.topics.enable: false`, `default.replication.factor: 3` and
    `min.insync.replicas: 2`;
  - no image ends in `:latest` or has no tag;
  - the `apache/kafka` tag is the same in `compose.yml`, both kits'
    `AbstractMessagingIntegrationTest` and both demos' compose files;
  - `bash -n` passes on every `*.sh`;
  - `dlt_replay_refuses_compacted_without_key`: `dlt-replay.sh` holds the refusal branch
    (`grep -q 'exit 2'` after a `compact` test).

- [ ] **Step 1:** Write the `platform` check. Run `bash scripts/check-skill.sh platform`. Expected:
  FAIL listing the missing files.
- [ ] **Step 2:** Write the files.
- [ ] **Step 3:** Run `bash scripts/check-skill.sh all`. Expected: ok. Run
  `bash S/platform/kafka/check-manifests.sh`. Expected: two rendered outputs, or `skipped: …`
  lines and exit 0. Run `docker compose -f S/platform/kafka/compose.yml up -d`, then
  `docker compose -f S/platform/kafka/compose.yml exec kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --describe --topic appointment.appointment.v1`.
  Expected: `PartitionCount: 6`, `ReplicationFactor: 1`, `cleanup.policy=compact`,
  `min.insync.replicas=1`. Then `down -v`.
- [ ] **Step 4:** Commit `feat(skill): platform/kafka — Strimzi manifests, topics, users, compose, UI, replay`, its message ending with the line `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

### Task 14: Reactive demo: `appointment` publishes `appointment.appointment.v1`

**Files** (under `demo/`):
- `gradle/libs.versions.toml`: add `testcontainers-kafka` as in the kit.
- `config/checkstyle/checkstyle.xml`: the Task 1 split and suppression. The inline-FQN rule's root
  becomes `com\.elioo\.(appointment|reporting)`.
- `services/appointment/build.gradle`: `implementation 'org.springframework.kafka:spring-kafka'`
  and `integrationTestImplementation libs.testcontainers.kafka`.
- `services/appointment/src/main/java/com/elioo/appointment/`:
  - `core/base/PublishedEntity.java`, and the Task 2 change in `core/base/BaseRepositoryCustomImpl.java`;
  - `core/messaging/*`: the kit's common and reactive messaging layers, rendered with root
    `com.elioo.appointment`, schema and service `appointment`;
  - `appointment/domain/Appointment.java`: a `version` field. `request` sets `1L`, `restore` takes
    it, and the transitions keep it;
  - `appointment/adapter/out/persistence/entity/AppointmentEntity.java` (`PublishedEntity`),
    `mapper/AppointmentEntityMapper.java`, and `AppointmentPersistenceAdapter.java` with
    `findLivePageAfter`;
  - `repository/AppointmentRepositoryCustom.java` and `AppointmentR2dbcRepositoryImpl.java`:
    `Flux<AppointmentEntity> selectLivePageAfter(UUID afterId, int size)`, ordered by id, through
    `selectByCriteria`;
  - `appointment/application/port/out/AppointmentPersistencePort.java`:
    `Flux<Appointment> findLivePageAfter(UUID afterId, int size)`, a system read with no caller,
    stated in its Javadoc;
  - `appointment/application/port/out/AppointmentChangePort.java`;
  - `appointment/adapter/out/messaging/AppointmentChangeAdapter.java` and `AppointmentChangedV1.java`
    (`appointmentId, doctorId, patientId, startsAt, status`);
  - `appointment/application/service/AppointmentService.java`: `request` → `CREATED`,
    `accept` → `CONFIRMED`, `decline` → `DECLINED`, `cancelOwn` → `CANCELLED`, each after the
    write, passing the persisted object;
  - `appointment/application/service/AppointmentRepublishService.java`: implements `Republisher`,
    pages of 500.
- `services/appointment/src/main/resources/`:
  - `application.properties` gains `spring.config.import=classpath:messaging.properties`;
  - `messaging.properties` (from the kit);
  - `db/changelog/add-appointment-version-column.sql` (`ALTER TABLE appointment.appointment ADD COLUMN version bigint NOT NULL DEFAULT 1`,
    with `COMMENT ON` and `--rollback`) and `create-outbox-event-table.sql`, both included last
    in the master.
- `services/appointment/src/test/`:
  - `ArchitectureTest.java` gets the Task 1 rules;
  - `AppointmentTest`, `AppointmentEntityMapperTest` and `AppointmentServiceTest` are updated;
  - new `appointment/adapter/out/messaging/AppointmentChangedV1ContractTest.java` and
    `resources/contracts/appointment.appointment.v1.json`.
- `services/appointment/src/integrationTest/java/com/elioo/appointment/integration/`:
  - `messaging/AbstractMessagingIntegrationTest.java` (as the kit's);
  - `appointment/AppointmentOutboxIntegrationTest.java`;
  - `appointment/AppointmentPublishIntegrationTest.java`;
  - `appointment/AppointmentRepublishIntegrationTest.java`.

**Interfaces (Consumes):** Tasks 2–10, and whatever the foundations and telemetry plans put in the
demo's `core/`. The demo's own `core/` is kept, and only the pieces named here are added or
changed.

- [ ] **Step 1: Write the failing tests:**
  - `AppointmentServiceTest`: each of request, accept, decline and cancel calls the port once with
    its change word and the persisted object; a refused transition calls it never.
  - `AppointmentOutboxIntegrationTest`: `publishesChangeInSameTransaction` for each of the four
    use cases (outbox row: topic, key, version 1 → 2, change), and `nothingAfterARollback`.
  - `AppointmentPublishIntegrationTest`: with Kafka and the relay on, a request yields one record
    on `appointment.appointment.v1`. Its key is the id, its headers carry
    `ce_type=appointment.appointment.CREATED`, and its `data` has exactly the five fields: no
    `reason`.
  - `AppointmentRepublishIntegrationTest`: `republishWritesEveryLiveAppointmentOnce`.
  - The contract test against the checked-in JSON.
- [ ] **Step 2:** Run `cd demo && ./gradlew :services:appointment:build`. Expected: fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `cd demo && ./gradlew :services:appointment:build`. Expected:
  `BUILD SUCCESSFUL`.
- [ ] **Step 5:** Commit `feat(demo): appointment publishes appointment.appointment.v1 through the outbox`, its message ending with the line `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

### Task 15: Reactive demo: the `reporting` service

**Files** (under `demo/`):
- `settings.gradle`: `include 'services:reporting'`.
- `Dockerfile`: `ARG SERVICE=appointment`, with every `services/appointment` path and the jar name
  taken from it.
- `services/reporting/build.gradle`: as appointment's, with `bootJar` `reporting.jar`, Kafka, and
  without `webclient`/resilience4j.
- `services/reporting/rest.http`.
- `services/reporting/src/main/java/com/elioo/reporting/`:
  - `ReportingApplication.java`;
  - `core/`: appointment's `core/`, package renamed, plus `core/messaging/` rendered for
    `reporting`;
  - slice `appointment/`:
    - `domain/AppointmentView.java` and `domain/DailyCount.java`;
    - `application/port/in/ApplyAppointmentChangeUseCase.java` and `AppointmentReportUseCase.java`;
    - `application/port/in/dto/request/ApplyAppointmentChangeRequestDto.java` and
      `dto/response/DailyCountResponseDto.java` (`UUID doctorId, LocalDate day, long count`);
    - `application/port/out/AppointmentViewPort.java`;
    - `application/service/ApplyAppointmentChangeService.java` and `AppointmentReportService.java`;
    - `adapter/in/messaging/AppointmentChangeListener.java` and `dto/AppointmentChangedV1.java`;
    - `adapter/in/controller/AppointmentReportController.java`:
      `GET /api/v1/reporting/admin/appointments/daily-counts?from=&to=`;
    - `adapter/out/persistence/AppointmentViewPersistenceAdapter.java`,
      `entity/AppointmentViewEntity.java`, and `repository/AppointmentViewR2dbcRepository.java`
      with its `Custom` and `Impl`.
- `services/reporting/src/main/resources/`:
  - `application.properties`: `spring.application.name=reporting`,
    `elioo.security.roles=admin`, and the messaging import;
  - `application-local.properties`, `messaging.properties` and `logback-spring.xml`;
  - `db/changelog/db.changelog-master.yaml`, `create-schema.sql` (schema `reporting`) and
    `create-appointment-view-table.sql`:
    - `id uuid PK`, then `doctor_id uuid`, `patient_id uuid`, `starts_at timestamptz` and
      `status varchar(16)`, all nullable;
    - `source_version bigint NOT NULL`, `deleted boolean NOT NULL DEFAULT false`;
    - the CHECK from Task 11, and `idx_appointment_view_starts (starts_at) WHERE NOT deleted`;
    - no outbox: reporting only consumes.
- `services/reporting/src/test/`: `ArchitectureTest.java`, `AppointmentViewTest`,
  `ApplyAppointmentChangeServiceTest`, `AppointmentReportServiceTest` and
  `AppointmentReportControllerTest`.
- `services/reporting/src/integrationTest/`:
  - `AbstractIntegrationTest`, `AbstractMessagingIntegrationTest` and `LiquibaseMigrationTest`;
  - security `TestJwts`/`TestSecurityConfig` (copied);
  - `appointment/AppointmentChangeListenerIntegrationTest.java` and
    `appointment/AppointmentReportApiIntegrationTest.java`.

**Interfaces (Produces):**

```java
public interface AppointmentReportUseCase {
    /** Admin only. Counts live copies with status REQUESTED or CONFIRMED per doctor per UTC day of startsAt,
     *  from..to inclusive; to before from, or a span over 31 days, is FIELD_INVALID. Ordered by day, then doctorId. */
    Mono<List<DailyCountResponseDto>> dailyCounts(LocalDate from, LocalDate to);
}
```

The query:
`SELECT doctor_id, (starts_at AT TIME ZONE 'UTC')::date AS day, count(*) AS n FROM reporting.appointment_view WHERE deleted = false AND status IN ('REQUESTED','CONFIRMED') AND starts_at >= :from AND starts_at < :toExclusive GROUP BY 1, 2 ORDER BY 2, 1`.

**Interfaces (Consumes):** Task 11's template shapes, which the slice follows with Source =
`Appointment`. The foundations plan's roles claim path is used for the `ADMIN` token, as
appointment's tests use it.

- [ ] **Step 1: Write the failing tests:**
  - `AppointmentChangeListenerIntegrationTest`: `requestedCountsConfirmedCounts`,
    `cancelledLeavesTheCount`, `olderEventIgnored`, `deletedThenTombstone` and
    `malformedGoesToReportingDltAppointment`. These publish envelopes with a test template to
    `appointment.appointment.v1`.
  - `AppointmentReportApiIntegrationTest`:
    - `countsPerDoctorPerDay`;
    - `patientTokenIs403` (another role);
    - `noTokenIs401`;
    - `rangeOver31DaysIsFieldInvalid`;
    - `toBeforeFromIsFieldInvalid`.
  - The unit tests at the use case's boundaries.
- [ ] **Step 2:** Run `cd demo && ./gradlew :services:reporting:build`. Expected: fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `cd demo && ./gradlew build`. Expected: `BUILD SUCCESSFUL` for both services.
- [ ] **Step 5:** Commit `feat(demo): reporting keeps appointment_view and serves daily counts`, its message ending with the line `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

### Task 16: Servlet demo: `appointment` publishes

Task 14 under `demo-servlet/`, in servlet form:
- the kit's servlet messaging layer;
- `AppointmentJdbcRepositoryImpl.selectLivePageAfter` returns `List`;
- the port and service are synchronous, and `Republisher.republishAll()` returns `long`.

The demo's Checkstyle has no blocking rule; only the inline-FQN root changes. Same tests, same
names.

- [ ] **Step 1:** Write the failing tests (Task 14's list).
- [ ] **Step 2:** Run `cd demo-servlet && ./gradlew :services:appointment:build`. Expected: fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run the same command. Expected: `BUILD SUCCESSFUL`.
- [ ] **Step 5:** Commit `feat(demo-servlet): appointment publishes appointment.appointment.v1`, its message ending with the line `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

### Task 17: Servlet demo: the `reporting` service

Task 15 under `demo-servlet/`, in servlet form:
- `AppointmentViewJdbcRepository` with `JdbcClient` in its `Impl`;
- `dailyCounts` returns `List<DailyCountResponseDto>`;
- the listener calls the use case directly;
- `PoolSettingsCheck`'s properties are set in reporting's `application.properties`.

`Dockerfile`/`settings.gradle` get the same changes as Task 15. Same tests, same names, same
answers.

- [ ] **Step 1:** Write the failing tests (Task 15's list).
- [ ] **Step 2:** Run `cd demo-servlet && ./gradlew :services:reporting:build`. Expected: fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `cd demo-servlet && ./gradlew build`. Expected: `BUILD SUCCESSFUL`.
- [ ] **Step 5:** Commit `feat(demo-servlet): reporting keeps appointment_view and serves daily counts`, its message ending with the line `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

### Task 18: Demo compose, the messaging smoke and `--demo-messaging`

**Files:**
- Modify `demo/docker-compose.yml` and `demo-servlet/docker-compose.yml`:
  - add `kafka`, `kafka-topics-render`, `kafka-topics` and `kafka-ui`, as in
    `platform/kafka/compose.yml`, with the topics read from `./kafka/topics`;
  - `reporting-postgres` (`postgres:17-alpine`, DB `reporting`, `${REPORTING_POSTGRES_PORT:-5434}`);
  - `reporting` (profile `app`, `build: { context: ., args: { SERVICE: reporting } }`,
    `${REPORTING_PORT:-8081}`, its own logs volume);
  - appointment gets `MESSAGING_ENABLED: "true"` and `KAFKA_BOOTSTRAP_SERVERS: kafka:9092`,
    depending on `kafka-topics` completing;
  - the mock issuer is unchanged; `ADMIN` is just another `role=` value.
- Create `demo/kafka/topics/` and `demo-servlet/kafka/topics/`, copies of the two demo topic files
  from Task 13, and `demo*/kafka/compose/{render-topics.sh,create-topics.sh}`, copies of the
  platform's scripts.
- Create `tests/messaging/demo-smoke.sh <demo dir>` (`set -euo pipefail`, compose project
  `elioo-messaging-smoke`, ports offset as in `tests/sample/up.sh`, cleanup on exit). Its steps
  and what each must show:
  1. Build both images; bring the stack up; wait for health `UP` on both apps.
  2. Get tokens for the doctor, the patient and `ADMIN`. Register the doctor (`POST …/doctor/me`)
     and the patient (`POST …/patient/me`).
  3. Book an appointment for tomorrow 10:00Z. Within 5 s, `daily-counts` for tomorrow shows
     `count` 1 for that doctor.
  4. Cancel it. Within 5 s the count is 0 (the entry is absent).
  5. `docker compose stop reporting`; book twice; `start reporting`. Within 15 s the count is 2.
  6. Stop reporting, then:
     - `TRUNCATE reporting.appointment_view`;
     - `kafka-consumer-groups.sh --group reporting --reset-offsets --to-earliest --topic appointment.appointment.v1 --execute`;
     - start reporting.

     Within 15 s the count is 2 again.
  7. Produce `not-json` with key = the step-5 appointment id
     (`kafka-console-producer.sh --property parse.key=true`). Then:
     - within 15 s, `reporting.dlt.appointment.appointment.v1` holds one record whose headers
       include `kafka_dlt-exception-fqcn` and no `kafka_dlt-exception-message`;
     - cancel that appointment; within 5 s the count is 1, so the partition moved on.
  8. `kafka/dlt-replay.sh reporting.dlt.appointment.appointment.v1` without `--key` exits 2
     (Review Focus 5). The script is copied from the platform into `demo*/kafka/`.
  9. Print `MESSAGING SMOKE OK`.
- Modify `scripts/build-sample.sh`: add mode `--demo-messaging`. It renders nothing, runs
  `bash tests/messaging/demo-smoke.sh demo` (reactive) or `demo-servlet` (`--stack servlet`), logs
  to `build/sample-logs/<stack>-demo-messaging.log`, and prints `ok   demo-messaging (<stack>)`.
  Update the usage text.

- [ ] **Step 1:** Write the smoke and the mode. Run `bash scripts/build-sample.sh --demo-messaging`.
  Expected: `FAIL sample: …` (compose has no Kafka yet).
- [ ] **Step 2:** Change both composes and add the topic files and scripts.
- [ ] **Step 3:** Run `bash scripts/build-sample.sh --demo-messaging` and
  `bash scripts/build-sample.sh --stack servlet --demo-messaging`. Expected:
  `ok   demo-messaging (reactive)` and `ok   demo-messaging (servlet)`.
- [ ] **Step 4:** Run `bash scripts/check-skill.sh all`. Expected: ok, including the
  `apache/kafka` tag agreement.
- [ ] **Step 5:** Commit `test(demo): messaging smoke — copy, catch-up, rebuild, dead letter (both stacks)`, its message ending with the line `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

### Task 19: Final verification

- [ ] **Step 1:** Run:
  - `bash scripts/check-skill.sh all`;
  - on both stacks, `bash scripts/build-sample.sh` in each of: the default mode, `--kit-only`,
    `--up`, `--messaging` and `--kit-only --messaging`;
  - `--functional` on reactive;
  - every fixture under `tests/sample/violations/{common,reactive,servlet}` on its stacks;
  - `(cd demo && ./gradlew build)` and `(cd demo-servlet && ./gradlew build)`;
  - `--demo-messaging` on both stacks.

  Expected: every line `ok`, with test counts reported.
- [ ] **Step 2:** Check that no name from check-skill's forbidden list, and no employer or client
  name, appears in new files: `bash scripts/check-skill.sh names`. Expected: `ok   names`.
- [ ] **Step 3:** Dispatch a whole-branch review against the spec and this plan's Review Focus.
- [ ] **Step 4:** Commit any review fixes, as `fix(…): …` with a failing test first (D20), each message ending with the line `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

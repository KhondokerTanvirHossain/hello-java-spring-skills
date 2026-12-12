## 16. Messaging

Services talk to each other over REST, and over Kafka when they tell each other that something
happened. The commonest use is a service keeping a copy of another service's data (the appointment
service showing a patient's name without calling the patient service on every request). A service
publishes a change through a table written in the same transaction as the change, and a consumer
keeps its own copy with one write that never moves backwards. (accepted: P50)

The pieces are opt-in. A service that neither publishes nor consumes carries none of them. A service
that does copies `kit/common/messaging/`, `kit/<stack>/messaging/` and the slice's
`templates/{common,<stack>}/messaging/` files (`kit/README.md`, `templates/README.md`).

### When to use it

- The caller needs the answer to finish its own work: **REST**.
- Telling others something happened, keeping copies of data, or work that must happen eventually
  but not now: **events**.
- **No request/reply over Kafka.** A copy is eventually consistent, so a service never decides
  from its copy what needs the owner's latest state at that moment: that is a REST call.

### The event

One topic per published entity, `<service>.<entity>.v<n>` (`patient.patient.v1`), owned by the
producing service. The record's key is the entity id as UUID text. The value is JSON with exactly
these five fields (`EventEnvelope`):

```json
{
  "id": "8d2c4f1e-5a3b-7c6d-9e0f-1a2b3c4d5e6f",
  "version": 7,
  "change": "UPDATED",
  "occurredAt": "2026-12-04T09:12:44.120Z",
  "data": { "givenName": "Amina", "familyName": "Rahman" }
}
```

- `version`: the entity's version after this change, strictly increasing per entity.
- `change`: `CREATED`, `UPDATED`, `DELETED`, or a word of the entity's own that a consumer may care
  about (`CANCELLED`, `RESCHEDULED`), documented per topic (`ChangeType.of("CANCELLED")`).
- `data`: the entity's public view, a record per topic version (`PatientChangedV1`), mapped from
  the domain and holding only what consumers need; never the table's shape. `null` on `DELETED`.
- Adding an optional field to `data` is not a breaking change. Any other change is a new topic
  version (`patient.patient.v2`), published alongside `v1` until no consumer reads `v1`.
- Headers, CloudEvents in Kafka binary mode: `ce_specversion=1.0`, `ce_id` (a UUID per event),
  `ce_type=<service>.<entity>.<change>`, `ce_source=/<service>`, `ce_time`,
  `content-type: application/json`, and the request's `traceparent` and `baggage`.
- Deleting is a `DELETED` event, then a tombstone (the key with a null value) so compaction removes
  the key. A soft delete (`deleted_at`) publishes `DELETED` the same way.
- A domain event (rare) goes through the same outbox with the same headers, to its own topic
  `<service>.<event>.v<n>`, not compacted, kept 7 days.

**Contract tests.** The template's `{{Feature}}ChangedV1ContractTest` makes the producer write the
checked-in example `contracts/<service>.<feature>.v1.json` and has a consumer read it, so a renamed
or retyped field fails a build, and an added optional field does not.

### Publishing

**A published entity** implements `PublishedEntity` and has a `version` column (§9, Published
entities). The persistence port's write methods return the domain object as written, with its new
version.

**The change port.** The slice declares `{{Feature}}ChangePort.changed(…, ChangeType)` and the
topic, `{{Feature}}ChangePort.TOPIC`, in `application/port/out`, implemented in
`adapter/out/messaging/{{Feature}}ChangeAdapter`, which maps the domain object to the topic's public
view and calls the kit's `OutboxWriter`. The use case calls
the port **after** the persistence write, in the same `@Transactional` method, so the entity row's
lock orders two writers of one key and the outbox's `seq` follows commit order per key. In a use
case that is also idempotency-marked the order is claim, persistence write, change port,
`complete(…)` (§6, §9).

**`OutboxWriter`** inserts the event into `outbox_event` in the caller's transaction (`seq bigserial`,
`id`, `topic`, `event_key`, `headers`, `payload`, `created_at`, `published_at`; `payload` is null for
a tombstone). Called without an actual transaction it throws `IllegalStateException`. A rollback removes
the event with the change. It stores the request's `traceparent` and `baggage` in `headers`. For
`DELETED` it writes the event and then the tombstone, in that order. Every use case that writes a
published entity has a test `publishesChangeInSameTransaction` (the outbox holds the event, at the
new version) and a rollback test (nothing after a failure): the template's
`{{Feature}}OutboxIntegrationTest`.

**The relay** (`OutboxRelay`) sends the outbox to Kafka. It runs only when
`elioo.messaging.enabled` and `elioo.messaging.relay.enabled` are both true (`MESSAGING_ENABLED`,
default `false`: without it nothing talks to Kafka, the outbox still fills, and a local run without
Kafka loses nothing). With it off, the service logs one WARN at start-up (`Messaging is off
(elioo.messaging.enabled=false): outbox rows are kept, nothing is sent …`), so an environment that
forgot the switch is not silent.
- **One leader per service.** The leader holds a session-level `pg_try_advisory_lock` on one
  dedicated connection outside the pool; the lock id is derived from the service name
  (`<service>-outbox-relay-lock` names its session). Another instance tries again each round. A
  connection the server ended is noticed at the next round, and that instance stops relaying. Every
  step on that connection has a time limit, the open (connect, TLS, login) included: 2 s on both
  stacks, so a database that takes the connection and never answers leaves the instance not leading
  and never holds up the relay's stop (`RelayLockTest`). The
  lock session sets TCP keepalives (30 s idle, 3 probes 5 s apart) and `tcp_user_timeout` 45 s, so
  the database ends the session of a leader whose host or network vanished within about 45 s, and
  the lock with it; to end it at once, `pg_terminate_backend` the session whose `application_name`
  is `<service>-outbox-relay-lock` (`platform/kafka/GO-LIVE.md`, Runbook).
- **The hand-off window** (accepted, P50). A leader whose session ended finishes the round it is in
  while another instance already leads. With Kafka failing, a send of that last round can wait in
  its producer for up to 30 s and land after the new leader's newer events of the same key: a live
  key can end on an older version on the compacted topic (copies never go back, a rebuild would), and
  a key deleted in that time comes back after its tombstone, on the topic and in every copy. It needs
  a forced leader change (a killed session, a lost network) during a Kafka outage. After one, the
  owner republishes its topics and sends that time's `DELETED` events again (GO-LIVE.md, Runbook).
- **A round** (every 200 ms): read up to 500 unpublished rows `order by seq`; issue every send in
  that order, outside any transaction; wait until every send has settled; then, in one short
  transaction, mark `published_at` on only the unbroken run of acknowledged rows from the start of
  the batch. At the first failure the rest go again next round, so an older event of a key never
  lands after a newer one. A crash between sending and marking sends the rows again; consumers
  ignore the duplicates.
- **A row Kafka refuses holds up every row behind it**: that is the price of the order. A topic that
  does not exist, or a write the service's ACL does not allow, refuses every time, so apply the
  topic's `KafkaTopic` and the publisher's ACL before the publisher runs with messaging on, and the
  same for a new topic version. A stuck row shows as `elioo.outbox.oldest.age` rising and
  `elioo.outbox.send.failures` growing every round, with one WARN naming its `topic`, `key`,
  `eventId` and `seq` (then DEBUG while the same row keeps failing, and one INFO `Outbox sends work
  again` once it goes). Fix the cause; never delete or mark the row by hand (GO-LIVE.md, Runbook).
- Producer: `acks=all`, idempotence on, `max.in.flight.requests.per.connection=5`, `zstd`, string
  key and value, `max.block.ms` 5 s, `delivery.timeout.ms` 30 s, `request.timeout.ms` 20 s (Kafka
  refuses a delivery timeout shorter than `linger.ms` plus `request.timeout.ms`).
- **Stopping.** A round ends only when every send it issued has settled, and the stop never releases
  the lock while a send is unsettled: the next leader could otherwise send a key's newer event before
  this one's older send lands. `messaging.properties` sets
  `spring.lifecycle.timeout-per-shutdown-phase=50s` for it. That limit is per phase, and the phases
  run one after the other: the relay's, the listener containers', the web server's graceful
  shutdown. A deployment gives the container their sum and a margin to stop (`stop_grace_period` in
  compose, `terminationGracePeriodSeconds` in Kubernetes): 110 s for a service that publishes or
  consumes (about 100 s at worst), 160 s for one that does both. A process killed sooner sends
  nothing more, and its lock ends with its database session.
- Published rows are deleted after 7 days (housekeeping, hourly).
- Metrics: `elioo.outbox.backlog` (rows), `elioo.outbox.oldest.age` (seconds),
  `elioo.outbox.send.failures`, `elioo.outbox.relay.leader` (0/1). Only the leader reports the
  backlog, so a dashboard takes the maximum across instances.

**Enabling messaging in a service** copies `kit/common/messaging/**` and `kit/<stack>/messaging/**`
to the same paths without `messaging/`, then makes three appends:
1. `apply from: rootProject.file('gradle/messaging.gradle')` at the end of the service's
   `build.gradle`: it adds `spring-boot-starter-kafka` (Boot 4's Kafka auto-configuration is in the
   starter, not in a bare `spring-kafka`) and the Kafka Testcontainers module for tests.
2. `spring.config.import=classpath:messaging.properties` in `application.properties`.
3. An include of `db/changelog/create-outbox-event-table.sql` at the end of the master changelog.

`elioo.messaging.relay.enabled=false` is for a consume-only service: it has no `outbox_event` table,
so nothing reads or cleans one. Services never create topics: `spring.kafka.admin.auto-create=false`
and `allow.auto.create.topics=false` are set in `messaging.properties`.

**Republish** writes every live entity of a topic to the outbox as `UPDATED` at its current version
and exits: for a new topic version, a lost topic, or a consumer that cannot replay. Run it once
after first enabling a publisher on an entity that already has rows: the outbox holds only the
changes made since, so without it a consumer never sees the rows that changed before.

A slice republishes its live rows only: a deleted row already sent its `DELETED` event and tombstone. The
tenant registry (`platform/tenant-registry`) is the exception: a removed tenant is never tombstoned, its record
stays on `platform.tenant.v1` as proof, so its `POST /api/tenants/republish` writes removed tenants again with the rest.

```
java -jar app.jar --elioo.messaging.republish=patient.patient.v1
```

The slice declares one `Republisher` bean per topic it owns, in `application/service`: it names the
topic by `{{Feature}}ChangePort.TOPIC` (the constant lives on the port, so the application layer
never depends on the adapter) and writes through the change port, as the use cases do. It pages its
live rows (`deleted_at IS NULL`) by id, each page in its own transaction, and:
- **reads each page `FOR SHARE`** (the persistence port's `findLivePageAfter(after, size)`; its
  repository runs `SELECT id … WHERE deleted_at IS NULL AND id > :after ORDER BY id LIMIT :size FOR
  SHARE`, then reads those rows). Without the lock, a row whose update is written but not yet
  committed is read at its old version while that update's event already holds a lower `seq`: the
  topic gets the newer version and then the older one, and compaction keeps the older;
- **reads each page to its end before writing its events** (reactive: `collectList()`). The read and
  the writes share the transaction's one connection, which takes a statement only once the last
  one's rows are all read: written while the read still streams, the events wait on the read, and a
  page above the driver's read-ahead (256 rows) never ends.

The kit's `RepublishRunner` takes the `Republisher` beans only when a run republishes, so a
republisher that reaches its repository needs no `@Lazy`. Its two methods carry no `@Transactional`,
with tenancy too: a transaction around `republishAll()` would take in every page's and grow with the
table, and the reactive `topic()` has no reactive type to run one on. Under tenancy they are the one
exception to `tenant_use_cases_are_transactional` (§18): each page's transaction is the tenant's, as
the runner binds each tenant around the run.

```java
// Servlet: application/service/PatientRepublishService.java
@Service
@RequiredArgsConstructor
public class PatientRepublishService implements Republisher {
    private static final int PAGE_SIZE = 500;
    private final PatientPersistencePort patientPersistencePort;   // findLivePageAfter: FOR SHARE
    private final PatientChangePort patientChangePort;
    private final TransactionTemplate transactionTemplate;

    @Override public String topic() { return PatientChangePort.TOPIC; }

    @Override public long republishAll() {
        long count = 0;
        UUID after = new UUID(0, 0);
        List<Patient> page;
        do {
            UUID from = after;
            page = transactionTemplate.execute(status -> {         // one page, one transaction
                List<Patient> live = patientPersistencePort.findLivePageAfter(from, PAGE_SIZE);
                live.forEach(patient -> patientChangePort.changed(patient, ChangeType.UPDATED));
                return live;
            });
            count += page.size();
            after = page.isEmpty() ? after : page.getLast().getId();
        } while (page.size() == PAGE_SIZE);
        return count;
    }
}

// Reactive: application/service/PatientRepublishService.java
@Service
@RequiredArgsConstructor
public class PatientRepublishService implements Republisher {
    private static final int PAGE_SIZE = 500;
    private final PatientPersistencePort patientPersistencePort;   // findLivePageAfter: FOR SHARE
    private final PatientChangePort patientChangePort;
    private final TransactionalOperator transactionalOperator;

    @Override public String topic() { return PatientChangePort.TOPIC; }

    @Override public Mono<Long> republishAll() {
        return writePage(new UUID(0, 0))
                .expand(page -> page.size() < PAGE_SIZE ? Mono.empty() : writePage(page.getLast().getId()))
                .reduce(0L, (count, page) -> count + page.size());
    }

    private Mono<List<Patient>> writePage(UUID after) {
        return patientPersistencePort.findLivePageAfter(after, PAGE_SIZE)
                .collectList()                                    // read to its end before writing
                .flatMap(page -> Flux.fromIterable(page)
                        .concatMap(patient -> patientChangePort.changed(patient, ChangeType.UPDATED))
                        .then(Mono.just(page)))
                .as(transactionalOperator::transactional);        // one page, one transaction
    }
}
```

A run with the property starts the web server like any run (so do not route traffic to it), but the
relay and every listener stay off, so the service that is running sends what the run wrote. It logs
`Republished: topic=…, count=…` and exits 0; a topic no `Republisher` owns exits 2; a failure exits 1.
Running it again only writes the same versions again, which a consumer ignores.

### Consuming

A consumer keeps its own table, `<entity>_view`, with only the fields it uses plus `source_version
bigint` and `deleted boolean`. Its id is the owner's entity id (not minted here), and it has no audit
columns: it is a copy, not this service's data, so its `*ViewEntity` is not a `BaseEntity`
(`ArchitectureTest.view_entities_are_copies`).

**The hexagon path.** The listener (`adapter/in/messaging/{{Source}}ChangeListener`, a
`@KafkaListener`, group id `spring.application.name`) reads the record, maps it to a request DTO and
calls an inbound use case (`Apply{{Source}}ChangeUseCase`), which calls an out-port
(`{{Source}}ViewPort`) implemented in `adapter/out/persistence/` like any table. The database is
reached only from there; adapters do not call each other; the service's own slices read the view
through the same out-port. Listeners only live in `adapter/in/messaging/`, and the owner's
`{{Source}}ChangedV1` record is copied into its `dto/` (this service's copy of the contract).

**`ViewSql`.** The persistence adapter's repository fragment builds its three statements with the
kit's `ViewSql`; each is one statement, conditional on the version in the write itself:
- `upsert`: `INSERT … ON CONFLICT (id) DO UPDATE SET … WHERE v.source_version < EXCLUDED.source_version`.
  The check is in the write, not a read then a write, so duplicates, replays, reordering and two
  events of one key at once all end at the highest version.
- `markDeleted` (a `DELETED` event): sets `deleted = true`, clears the data columns and keeps the
  version, so a late older `UPDATED` cannot bring the row back. For an id never seen (a rebuild, a
  new consumer) it inserts a deleted marker row, with the same effect.
- `removeTombstoned` (the tombstone): `DELETE … WHERE id = :id AND deleted = true`, so a tombstone
  can never remove a live row.

Each answers whether it changed the copy (false: older or repeated, ignored).

**Order.** A partition's records are processed one at a time, in order, and an offset is committed
only after the write commits (`ack-mode=record`, auto-commit off). A failing record keeps the ones
behind it from being applied first.

**Reading the copy.** A copy is eventually consistent and never used for a decision that needs the
owner's latest state (§16, When to use it).

### Errors and dead letters

The kit's error handler (`DeadLetters`) decides by the failure:
- **A dependency unavailable** (a database or downstream that cannot be reached: a transient data
  access error, `DATABASE_ERROR`, `DOWNSTREAM_UNAVAILABLE`): retried in place with a back-off from 1 s
  doubling to 60 s, **without limit**. The listener container is paused between attempts (Spring
  Kafka 4.1.3 pauses the whole container), so nothing behind the record is skipped. One WARN says
  that a record waits on an outage; `elioo.messaging.paused.partitions` shows the stall.
- **Any other database error is an outage too, on purpose.** The template's view adapter answers
  `CONFLICT` for a constraint violation and `DATABASE_ERROR` for every other failure, a bug in its
  mapping or SQL included: such a record pauses its partition and retries without limit, and the
  stall raises the alert. An outage taken for poison would dead-letter real data; a bug taken for
  an outage only stops the partition until it is fixed and deployed.
- **Anything else is poison** (unreadable JSON, a contract violation, a constraint violation, a bug
  outside the database write):
  3 attempts one second apart, then the dead-letter topic `<consumer-service>.dlt.<source-topic>` on
  the same partition number, and the partition moves on. The record keeps its key, value and
  headers, and gains the error's class (`kafka_dlt-exception-fqcn`) and its original topic,
  partition and offset; the exception-message and stack-trace headers are excluded, because a message
  can carry payload values and dead-letter topics are kept 14 days. A constraint violation is logged
  by its constraint name, never the row (P17).
- Meters: `elioo.messaging.dead.letters` (tag `topic` = the source topic),
  `elioo.messaging.paused.partitions`, `elioo.messaging.retries` (tag `kind` = `transient` or
  `poison`). Consumer lag comes from Kafka Exporter.
- **Accepted limits** (P50): an outage pauses the partition only once it surfaces as an error. A
  database that refuses or resets connections does at once. On the servlet stack one that stops
  answering without either can hang the listener (Hikari skips its alive check for a connection used
  in the last 500 ms, and JDBC has no socket timeout). On both stacks a statement already running when
  the database stops answering waits without bound, until Kafka's `max.poll.interval.ms` ends the
  consumer's membership and the partition is assigned again; the upsert is idempotent.

**Replay or republish.** When the cause of a dead letter is fixed, `platform/kafka/dlt-replay.sh
<dead-letter-topic> [--key <id>]` copies its records back to the source topic for the consumer to
retry. On a compacted data topic a replayed old record becomes the newest offset of its key, so the
script refuses it without `--key` and `--yes`. For a data topic **republish** from the owner instead
(§16 Publishing): it writes the current version, so a rebuild can never restore stale state. Replay is
for domain-event topics (not compacted) and for a single key you have checked.

### Rebuilding a copy

A consumer that lost its view, or was away longer than 7 days, rebuilds it from the compacted
topic, which holds every live entity's latest state. Within 7 days it catches up on its own: a data
topic keeps every record at least 7 days before compaction (`min.compaction.lag.ms`), so it reads
each `DELETED`, not only the tombstone (kept 7 days, `delete.retention.ms`), which removes only a copy
already marked deleted. To rebuild:
1. Stop the consumer.
2. Clear its view table.
3. Reset its group's offsets to the start (`kafka-consumer-groups --reset-offsets --to-earliest
   --group <service> --topic <topic> --execute`).
4. Start it. It applies each record by version, so the copy ends at the topic's state.

If the topic itself is lost, or its `data` changed to a new version, the owner republishes it first.

### Tracing, logs and metrics

- The outbox row stores the request's `traceparent` and `baggage` (`userId`, P42). The relay's
  producer span has that stored context as its parent, so the consumer continues the request's trace
  and its log lines carry the original `traceId` and `userId` (Micrometer observation is on for the
  producer and the listeners, P43).
- Log lines name topic, partition, offset, key and event id: never the payload, and never an
  exception message beyond what §7 allows. The template listener logs one DEBUG line per record,
  with those ids only.
- Metrics are listed above (relay under Publishing, errors under Errors and dead letters).

### Running Kafka

`platform/kafka/` holds the setup: Strimzi manifests for Kubernetes (the production path: the
cluster, one `KafkaTopic` per topic with the production values, one `KafkaUser` per service with its
ACLs, `GO-LIVE.md`), a compose file for development and demos (one node, the same topic files, a
Kafka UI), and `dlt-replay.sh`. Topics are declared there, in the system's `strimzi/topics/`, and
created by whoever runs Kafka, never by a service.

- Data topics: `cleanup.policy=compact`, `min.insync.replicas=2`, 6 partitions, 3 replicas,
  `delete.retention.ms` 7 days, `min.compaction.lag.ms` 7 days (every record, `DELETED` included,
  stays at least that long before compaction may drop it; the topic holds 7 days of full history).
- Domain-event topics: `cleanup.policy=delete`, `retention.ms` 7 days.
- Dead-letter topics: `cleanup.policy=delete`, `retention.ms` 14 days, 6 partitions.
- Cluster defaults: `default.replication.factor=3`, `min.insync.replicas=2`,
  `auto.create.topics.enable=false`. A one-node environment overrides every topic to one replica and
  `min.insync.replicas` 1.
- Kafka Connect (accepted: P52, §19) runs beside the brokers for analytics: one image, a `KafkaConnect`
  with `KafkaUser` `kafka-connect`, and its own compacted topics `connect.configs` (1 partition),
  `connect.offsets` (25) and `connect.status` (5). Debezium writes `cdc.<context>.<table>`
  (`delete`, 7 days, 6 partitions), `cdc.signal.<service>` and `cdc.heartbeat.<service>`, all declared
  in `strimzi/topics/`. **A service never produces to or consumes a `cdc.*` topic**: they belong to the
  analytics pipeline, and a service's events stay on the outbox.
- Erasure: delete at the owner publishes `DELETED` and a tombstone. Copies elsewhere expire on their
  own clocks: published outbox rows after 7 days, a data topic's older records of a key after 7 days
  (then compacted), its tombstone 7 days after that, domain-event topics after 7 days, dead-letter
  topics after 14 days.

### With tenancy

A service that serves tenants (§18, accepted: P51) shares its topics between tenants, and every
event carries its tenant:

- **The header** `tenant-id` holds the slug of the tenant whose transaction wrote the event, beside
  the CloudEvents headers. Audit events carry it too (§17).
- **The key** is `<slug>:<id>` (`EventKey`), so one entity's events stay on one partition per tenant
  and two tenants' ids never share a key; the tombstone has the same key. A consumer reads the id with
  `EventKey.parse(record.key()).id()`, with tenancy or without.
- **A consumer writes in the header's tenant.** `TenantRecordInterceptor`, on every listener container
  factory, binds the header's tenant for the record, so the use case's transaction is that tenant's
  and the copy lives in that tenant's schema. A record **without a tenant** (no `tenant-id`, or one
  that is no slug) goes to the dead-letter topic at its first attempt, with no retry
  (`MissingTenantException`): it could only be applied in the wrong tenant or none; so does one for a
  tenant the directory holds as `removed`, and one whose `<slug>:<id>` key names another tenant than
  its header. A tenant the directory does not hold yet is a transient
  failure (`TENANT_NOT_READY`, with `isolation=rls` too): the partition pauses and retries until it does.
  So is every record until the directory has been read to the end once: the listeners start before
  it is, and a tenant held as live by then may be one whose `removed` record is still to come. The
  listener never runs for a refused record. A record of a platform topic (`platform.*`)
  passes unchanged with no tenant bound: it is about a tenant, not data in one (§18).
  A container built by hand or a batch listener has no interceptor: do not use one under tenancy.
- **The outbox** is `platform.outbox_event`, one per database, its `tenant_id` filled by the tenant's
  transaction (§9, §18). **The relay runs once per database alias**, each with its own advisory lock and
  meters tagged `database=<alias>`, as the app login, which reads every tenant's rows there.
- **Republish runs per tenant**: the `Republisher` runs once for each tenant placed in this context
  (with `elioo.tenancy.isolation=rls`, each tenant not removed), in slug order, with that tenant bound,
  so each page is written in the tenant's transaction and its events carry it. It logs
  `Republished: topic=…, tenant=…, count=…` per tenant, then the total; the first tenant that fails
  ends the run with 1.

### Tests

Integration tests run against real Postgres and Kafka (Testcontainers, the one `apache/kafka`
image); the kit's own (`kit/<stack>/messaging/src/integrationTest/`) prove the outbox, the relay
(order, one leader, Kafka down then up, a send failing mid-batch), the listener (newer applied, older
and duplicate ignored, a tombstone never removing a live row), errors (an outage pauses and recovers,
a malformed record dead-lettered after 3 attempts), tracing and republish. The slice adds:
- `Apply{{Source}}ChangeServiceTest`: newer applied, older ignored, `DELETED` then the tombstone.
- `{{Source}}ChangeListenerIntegrationTest`: an unreadable event is dead-lettered.
- `{{Feature}}OutboxIntegrationTest`: `publishesChangeInSameTransaction` and a rollback.
- `{{Feature}}ChangedV1ContractTest`: the checked-in example.

### Reactive

The change port returns `Mono<Void>`, `OutboxWriter.write(…)` returns a `Mono` and joins the
caller's transaction (`TransactionalOperator`, §9); the trace and `userId` it stores come from the
Reactor context. The relay's sends run on a bounded scheduler of their own, never an event-loop
thread, and the lock connection comes from the pool's unpooled factory.

The listener is a plain `void` method run on the container's thread (never an event-loop thread),
and it calls the reactive use case and waits with `.block()`:

```java
@KafkaListener(topics = TOPIC)
public void on(ConsumerRecord<String, String> record) {
    // …read the record…
    applyAppointmentChangeUseCase.apply(toRequest(event)).block();
}
```

This is the one place a reactive service may call `block()`, and only in a `*Listener` class of
`adapter/in/messaging/` (Checkstyle suppression scoped there; violation fixture
`checkstyle_block_outside_listener`). The only other suppression is `block(Duration)` in an
`adapter/in/schedule/*Job` class, the analytics refresh (§19). Spring Kafka's `Mono`-returning listeners are never used: they
process a partition's records concurrently, so a failing record would not hold back the ones behind
it. A kit test proves the listener never runs on a Reactor thread. A `Republisher` returns
`Mono<Long>`.

### Servlet

Everything is plain blocking code. The change port returns `void`, `OutboxWriter.write(…)` is a `JdbcClient`
insert that joins the service method's `@Transactional`, and the listener is a plain `void` method
on the container's thread calling the use case directly. The relay runs on one platform thread of its
own (`elioo-outbox-relay`), never a request thread, and its lock connection is one driver connection
outside Hikari. A `Republisher` returns `long`.

### Rules

- **Enforced** Kafka producer types only in `core.messaging`: a data change reaches Kafka only through the outbox (`ArchitectureTest.kafka_producers_only_in_core_messaging`). (accepted: P50)
- **Enforced** Kafka types only in `core.messaging` and `adapter.in.messaging`, and every `@KafkaListener` method returns `void` (`kafka_types_only_in_core_and_inbound_messaging`, `kafka_listeners_return_void`). (accepted: P50)
- **Enforced (kit)** `OutboxWriter` writes only in the caller's transaction.
- **Convention** Every use case that writes a published entity calls its change port after the persistence write, in the same `@Transactional` method, and has a `publishesChangeInSameTransaction` and a rollback test.
- **Enforced (kit)** A `PublishedEntity`'s `version` is incremented by every `update` and `updateOwned` and is never a field key.
- **Convention** Topic `<service>.<entity>.v<n>`, keyed by the entity id (with tenancy `<slug>:<id>`, `EventKey`, and the `tenant-id` header), carrying the full public view (a record per topic version, never the table's shape); a breaking change is a new topic version.
- **Convention** A consumer applies an event only with the version-conditional write (`ViewSql`); `DELETED` keeps a marker; a tombstone deletes only `deleted = true` rows.
- **Convention** Topics are declared in the system's `strimzi/topics/` and never created by a service.
- **Convention** No payload, personal or health data in keys, headers, logs or topic names: log topic, partition, offset, key and event id.
- **Convention** No request/reply over Kafka; a copy never decides what needs the owner's latest state.
- **Enforced** [reactive] `.block()` only in `adapter/in/messaging/*Listener.java`, on the container's thread, and `.block(Duration)` only in `adapter/in/schedule/*Job.java` (§19) (Checkstyle `blockCall` and `blockUnbounded` suppressions, the second for listeners only; violation fixtures `checkstyle_block_outside_listener`, `checkstyle_block_in_job`).
- **Enforced** A `*ViewEntity` lives in `adapter.out.persistence.entity` and is never a `BaseEntity`: a copy has the owner's id and no audit columns (`ArchitectureTest.view_entities_are_copies`). (accepted: P50)
- **Convention** `outbox_event` and `*_view` tables are the stated exceptions to §10's table rules.
- **Enforced (kit)** Transient failures retry forever with the listener paused; others go to `<consumer>.dlt.<source>` after 3 attempts, without the exception-message or stack-trace headers.
- **Enforced (kit)** With tenancy a record without a `tenant-id` slug goes to the dead-letter topic at its first attempt, and every other record is applied in its header's tenant (`TenantMessagingIntegrationTest`: `kafkaMessageWithoutTenantGoesToDlt`, `consumerWritesIntoHeaderTenant`); a record of a `platform.*` topic passes unchanged with no tenant bound (`TenantRecordInterceptorTest`). (accepted: P51)

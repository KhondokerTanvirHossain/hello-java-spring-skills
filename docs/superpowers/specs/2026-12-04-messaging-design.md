# Event messaging on Kafka — design

Status: approved by Tanvir, 2026-12-04 (build after all four platform designs are confirmed)
Part of: platform pieces the skill provides — flags server, auth, gateway, event messaging
(designed in that order; built after all four designs are confirmed).
Depends on: guide §9 (persistence, transactions), §7 (logging), P42 (trace and `userId` baggage),
P43 (OTLP); feeds P45 (read models) and P46 (audit through an outbox), both designed after this.

## 1. Intent

Services in the skill only talk over REST today, and `core/event/` is in-process only. Tanvir's
systems mostly need one thing from a broker: **other services keeping copies of a service's data**
(the appointment service showing a patient's name without calling the patient service on every
request). Work with no user behind it also goes through events (auth design: no client
credentials).

This design gives every service, on both stacks, one way to publish its data changes reliably and
one way to keep a copy of another service's data, on Kafka that the team runs itself, with the
setup to run it.

When to use it (the guide's rule): the caller needs the answer to finish → REST; telling others
something happened, keeping copies, or work that must happen eventually but not now → events. No
request/reply over Kafka.

What success looks like: a patient is renamed through the patient service; within a second the
appointment service's own `patient_view` row has the new name and its next response shows it,
with no call between them. The patient service's database commits and Kafka is down: nothing is
lost, the change goes out when Kafka is back. The appointment service's view is wiped: it replays
the topic and ends with exactly the current state of every patient.

## 2. Goals, non-goals, anti-goals

Goals
- Kafka, run by the team itself (Tanvir, 2026-12-04).
- Data-change events carrying **the entity's full current state** (Tanvir, 2026-12-04): keyed by
  entity id, versioned, on compacted topics, so a copy can be built from the topic alone.
- Nothing published that did not commit, nothing committed that is not published (outbox).
- Consumers that are correct under duplicates, replays and reordering.
- Both stacks; kit support; a demo with a publisher and a consumer.
- The setup to run Kafka: Kubernetes (Strimzi) and compose.

Non-goals (now)
- Request/reply over Kafka.
- Schema registry, Avro or Protobuf.
- Kafka Connect, Debezium, Kafka Streams, ksqlDB.
- Exactly-once across Kafka and Postgres (at-least-once plus idempotent consumers instead).
- Sagas or process managers (a later design if a system needs one).
- The cached-client pattern and the audit service (P45, P46, after this).
- Production Kafka on Docker Swarm (Kubernetes with Strimzi is the supported production path;
  compose is for development and demos).

Anti-goals (a failure even if it works)
- A service writes to Kafka directly from a request (outside the outbox) for a data change.
- A consumer's copy can move backwards (an older version overwriting a newer one).
- A topic created by whichever service starts first, with default settings.
- Personal or health data in keys, headers, logs or topic names.
- A reactive service blocking an event-loop thread to consume.
- Reading another service's database or Redis instead of its events (P45's rule).

## 3. Decided with Tanvir (2026-12-04)

| Question | Decision |
|---|---|
| Broker | Kafka |
| What events mostly carry | data changes other services keep copies of |
| Event content | (a) the entity's full current state, compacted topics, a version, a `change` field; domain events only where needed |
| Who runs Kafka | the team itself, so the skill ships the setup |
| Topics | declared in the repository and applied by whoever runs Kafka; never created by a service at startup (my lean, not contested) |

## 4. Approaches considered

- **Event content: full state (chosen) vs domain events.** Full state makes copies self-healing
  and rebuildable from a compacted topic; domain events need every event kept forever and every
  consumer to apply every type correctly.
- **Publishing: an outbox in each service with an in-service relay (chosen)** vs Debezium reading
  the database log (one more component, Kafka Connect, to run) vs writing to Kafka after commit
  (loses events on a crash).
- **Running Kafka: Strimzi on Kubernetes (chosen)** vs hand-written StatefulSets (we would own
  rolling upgrades, certificates and users) vs a managed service (Tanvir runs it himself).

## 5. The design

### 5.1 The event

Topic `<service>.<entity>.v<n>` (`patient.patient.v1`), owned by the producing service. Key: the
entity id (UUID as text). Value, JSON:

```json
{
  "id": "8d2c4f1e-…",
  "version": 7,
  "change": "UPDATED",
  "occurredAt": "2026-12-04T09:12:44.120Z",
  "data": { "givenName": "…", "familyName": "…", "dateOfBirth": "…" }
}
```

- `version`: the entity's version after this change, strictly increasing per entity.
- `change`: `CREATED`, `UPDATED`, `DELETED`, or an entity-specific word a consumer may care about
  (`CANCELLED`, `RESCHEDULED`), documented per topic.
- `data`: the entity's **public view**: a record per topic version (`PatientChangedV1`), mapped
  from the domain, containing only what consumers need; never the table's shape. `null` on
  `DELETED`.
- A breaking change to `data` is a new topic version (`v2`), published alongside `v1` until no
  consumer reads `v1`. Adding an optional field is not breaking.
- Headers: CloudEvents attributes in Kafka binary mode (`ce_specversion=1.0`, `ce_id` a UUID per
  event, `ce_type=<service>.<entity>.<change>`, `ce_source=/<service>`, `ce_time`),
  `content-type: application/json`, and the request's `traceparent` and `baggage` (§5.5).
- Deletion: a `DELETED` event, then a tombstone (key, null value) so compaction removes the key.
  Soft delete (`deleted_at`) publishes `DELETED` the same way.
- Domain events (rare): same outbox and headers, their own topic `<service>.<event>.v<n>`, not
  compacted, kept 7 days.

### 5.2 Versions on published entities

A published entity gets a `version bigint not null default 1` column. It is **a publish counter,
not optimistic locking**: the skill updates through `update(id, fields)` and `updateOwned(…)` with
a field map, so there is no expected version to compare and no 409. Every write path increments it
in the same statement (`set …, version = version + 1 … returning version`); the insert starts it
at 1. The row lock that the update takes serialises concurrent writers of one entity, so each gets
a distinct, increasing version, in commit order.

The domain model of a published entity carries `version` (read-only, restored from the row like
the audit fields). The persistence port's write methods return the domain object as written, with
its new version; the application service passes that object to the change port (§5.3). Nothing is
exposed to clients (no ETag), and nothing else changes for entities that are not published.

### 5.3 Publishing: the outbox

- Table `outbox_event` in the service's schema (a kit Liquibase changeset the service includes when
  `elioo.messaging.enabled=true`): `seq bigserial` (order), `id uuid`, `topic text`, `event_key
  text`, `headers jsonb`, `payload jsonb` (null for a tombstone), `created_at timestamptz`,
  `published_at timestamptz null`.
- The slice declares an out-port per published entity, `PatientChangePort.changed(Patient,
  ChangeType)`, implemented in `adapter/out/messaging/` by mapping to the public view and calling
  the kit's `OutboxWriter`, which inserts the row **in the caller's transaction** (R2DBC or JDBC,
  the same `@Transactional` service method, §9). A rollback removes the event with the change.
- The application service calls the port in every use case that writes a published entity,
  **after** the persistence write in the same transaction: the entity row's lock then orders two
  writers of one key, so `seq` (taken at the outbox insert) follows commit order per key. Each
  such use case has a test that the outbox holds the event after it and nothing after a rollback
  (template test `publishesChangeInSameTransaction`).
- **The relay** (kit `OutboxRelay`, on by default when messaging is enabled). **Only one
  instance relays at a time**, so events of one key reach the topic in commit order (compaction
  keeps the last offset per key, so order on the topic matters, not only to consumers):
  - Leadership: the relay holds a session-level `pg_try_advisory_lock(<service lock id>)` on one
    dedicated connection kept for that purpose (outside the pool's transactions). Instances that
    do not get it try again each round; if the leader dies its connection closes and the lock is
    free.
  - Each round (every 200 ms): a short read of up to 500 unpublished rows `order by seq`; then,
    **outside any database transaction**, the sends in that order; then a short transaction marks
    `published_at` on **only the unbroken run of acknowledged rows from the start of the batch**.
    At the first failure the round stops; the failed row and everything after it stay unpublished
    and go again next round, so an older event of a key can never land after a newer one.
  - No transaction or pooled connection is held during Kafka I/O (§9). On the reactive stack the
    sends run on a bounded scheduler, never an event-loop thread (`KafkaTemplate.send` can block
    on a metadata fetch).
  - The relay's producer fails fast when Kafka is down (`max.block.ms` 5 s,
    `delivery.timeout.ms` 30 s), so a round ends quickly and retries.
  - A crash after sending and before marking sends those rows again: consumers ignore the
    duplicates.
- Producer: `acks=all`, idempotence on, `max.in.flight.requests.per.connection=5`, compression
  `zstd`, key and value as strings.
- Published rows are deleted after 7 days by the relay's housekeeping.
- `outbox_event` is an exception to the table rules (§9): `seq bigserial`, no audit columns, no
  `deleted_at`; RULES and ArchitectureTest state it.
- **Republish**: running the service with `--elioo.messaging.republish=<topic>` writes every live
  entity of that topic to the outbox as `UPDATED` (current version), then exits. Used for a new
  topic version, a lost topic, or a new consumer that cannot replay.

### 5.4 Consuming: copies (read models)

- A consumer keeps its own table, `<entity>_view` in its schema, with only the fields it uses,
  plus `source_version bigint` and `deleted boolean`. Its id is the owner's entity id (not minted
  here); it has no audit columns (it is a copy, not this service's data). RULES and ArchitectureTest
  state the exception.
- **Hexagon**: the listener (`adapter/in/messaging/<Entity>ChangeListener`, Spring Kafka
  `@KafkaListener`, group id = the consumer's service name) maps the event and calls an inbound
  use case (`Apply<Entity>ChangeUseCase`) in `application/`, which calls an out-port
  (`<Entity>ViewPort`) implemented in `adapter/out/persistence/` with its `<Entity>ViewEntity` in
  `adapter/out/persistence/entity/`, like any table. The database is still reached only from
  `adapter/out/persistence`; adapters do not call each other. The service's own slices read the
  view through the same out-port.
- The view adapter applies an event with **one conditional upsert**:
  `insert … on conflict (id) do update set … where <view>.source_version < excluded.source_version`.
  The check is in the write, not read-then-write, so duplicates, replays, reordering and two
  events of one key processed at once all end at the highest version.
- `DELETED` sets `deleted = true`, clears the data columns and keeps the version (so a late older
  `UPDATED` cannot bring the row back); the tombstone then removes the row **only where
  `deleted = true`** (a conditional delete), so it can never remove a live row.
- Offsets are committed only after the write commits.
- **Records of a partition are processed one at a time, in order, on both stacks**, so a failing
  record pauses its partition and nothing behind it is applied first. **Servlet**: a plain listener
  method, JDBC, the container's own thread. **Reactive**: also a plain listener method on the
  container's own thread (never an event-loop thread), which calls the reactive use case and
  **waits for it with `block()`**. This is the one exception to the reactive no-blocking rule: it
  is allowed only in `adapter/in/messaging/` listener classes (Checkstyle suppression scoped to
  that package), and a kit test proves the listener never runs on a Reactor thread. Spring
  Kafka's `Mono`-returning listeners are not used: they process a partition's records
  concurrently, so a retrying record would not pause the ones behind it.
- **Errors**:
  - The database or another dependency unavailable: retried in place, backing off from 1 s to at
    most 60 s, **without limit** (the partition pauses; nothing is skipped; a metric shows the
    stall).
  - Anything else (unreadable JSON, a contract violation, a bug): 3 attempts, then the record goes
    to the dead-letter topic `<consumer-service>.dlt.<source-topic>` (as many partitions as the
    source: the recoverer keeps the partition number) with the error class in a header; the
    recoverer's exception-message and stack-trace headers are **excluded**, because a message can
    carry payload values and dead-letter topics are kept 14 days (logs keep messages under D17;
    headers on a stored record are not logs). The partition moves on, and a metric counts it for
    an alert.
- **Rebuild**: stop the consumer, clear its view table, reset its group's offsets to the start
  (`kafka-consumer-groups --reset-offsets --to-earliest`), start it. The README gives the steps;
  the compacted topic holds every live entity's latest state.
- Copies are eventually consistent: a consumer never uses its copy for a decision that needs the
  owner's latest state at that moment (that is a REST call, §1's rule).

### 5.5 Tracing and logging

- The outbox row stores the request's `traceparent` and `baggage` (`userId`, P42) in `headers`. The
  relay sends each record inside a producer observation **whose parent is that stored context**
  (not a link, and not the relay's own context), so the template's observation writes the
  request's trace into the record and the consumer continues the request's trace: its log lines
  carry the original `traceId` and `userId`.
- Spring Kafka observation on for the producer and the listeners (Micrometer, P43).
- Log lines name topic, partition, offset, key (a UUID) and event id; never the payload.
- Metrics: outbox backlog (unpublished rows, oldest age), relay send failures, consumer lag (from
  Kafka's exporter), records sent to dead-letter topics, paused partitions.

### 5.6 Kit and slice layout (both stacks)

- `core/messaging/`: `OutboxWriter`, `OutboxRelay`, `EventEnvelope`, `ChangeType`, the producer and
  listener-container configuration (error handler, observation, JSON), `MessagingProperties`
  (`elioo.messaging.enabled`, relay interval, batch size, lock id), the republish runner, the
  outbox Liquibase changeset.
- Slice: `adapter/out/messaging/` (the change port's implementation and the public-view record),
  `adapter/in/messaging/` (listeners only); the view's entity, repository and adapter live in
  `adapter/out/persistence/` like any table (§5.4).
- Off by default; a service without messaging carries none of it.
- Guide: a new section **§16 Messaging** (when to use it, the event, publishing, consuming, errors,
  rebuild, tests); §4 gains the two slice folders; §9 the `version` column for published entities.
- `RULES.md`: data changes are published only through the outbox; a consumer applies an event only
  with a version-conditional write; topics are never created by services; no payload in logs; no
  request/reply over Kafka.
- `decisions.md`: **P50 Event messaging on Kafka** (P47 flags server, P48 auth, P49 gateway).
- `SKILL.md` names the trigger ("publish events", "Kafka", "keep a copy of another service's data").

### 5.7 Running Kafka (`skills/elioo-java-style/platform/kafka/`)

**Kubernetes (production path)**, with the Strimzi operator (latest 1.x at build time):
- `strimzi/kafka.yaml`: a `Kafka` resource in KRaft mode with a `KafkaNodePool` — 3 nodes with
  combined controller and broker roles in production, 1 in development; Kafka 4.x; persistent
  volumes; an internal TLS listener with SCRAM-SHA-512 authentication; `simple` authorization;
  defaults `default.replication.factor=3`, `min.insync.replicas=2`, `auto.create.topics.enable=false`;
  the Topic and User operators; Prometheus metrics for brokers and Kafka Exporter for consumer lag
  (scraped by whatever the observability skill sets up).
- `strimzi/topics/`: one `KafkaTopic` per topic, kept in the system's repository, with the
  production values; a one-node environment (Strimzi development pool, compose) applies an
  override setting `replicas: 1` and `min.insync.replicas: 1` (a Kustomize patch on Kubernetes;
  the compose initialiser applies the same override), otherwise topic creation fails and
  `acks=all` sends are refused. Data topics
  `cleanup.policy=compact`, `min.insync.replicas=2`, 6 partitions, `delete.retention.ms` 7 days
  (how long a tombstone stays: a consumer away longer must rebuild); domain-event topics `delete`,
  7 days; dead-letter topics `delete`, 14 days, 6 partitions (as their sources).
- `strimzi/users/`: one `KafkaUser` per service with its ACLs: write and describe on its own
  topics; read on the topics it consumes and on its own consumer group; write on its own
  dead-letter topics. Strimzi puts each user's password in a Secret the service mounts.
- A Kafka UI (kafbat `kafka-ui`), internal only, read-only in production, for topics, lag and
  dead letters; never routed by the gateway.
- `GO-LIVE.md`: install the operator, apply the cluster, topics and users, wire each service's
  Secret, check replication and `min.insync.replicas`, check the UI and the metrics, run the
  smoke.

**Compose (development, demos)**:
- `compose.yml`: one Kafka node in KRaft mode (the official `apache/kafka` image, pinned), plain
  text, no authentication; the UI; a one-shot container that creates the topics **from the same
  `strimzi/topics/` files** (read with `yq`), so topic settings have one source.

**Dead letters**: `dlt-replay.sh <dead-letter-topic> [--key <id>]` copies records back to the
source topic for the consumer to retry, once the cause is fixed. The README covers when to replay
and when to republish instead.

### 5.8 Demo

The demos' `appointment` service already owns its patients and doctors (tables, foreign keys,
ownership by `user_id`); that stays. Instead:
- `appointment` **publishes** `appointment.appointment.v1`: its `appointment` table gains the
  `version` column; the public view is `appointmentId`, `doctorId`, `patientId`, `startsAt`,
  `status` (ids and times only; no names, no notes).
- A new small **`reporting`** service in each demo (`demo/` reactive, `demo-servlet/` servlet)
  keeps `appointment_view` and serves `GET /api/v1/reporting/admin/appointments/daily-counts`
  (counts per doctor per day) from its copy alone.
- Compose adds Kafka, the UI and the topic initialiser.
- The smoke: book an appointment, the count rises within 5 s; cancel it, the count falls; stop
  `reporting`, book twice, start it, it catches up; clear `appointment_view`, reset offsets, the
  same counts come back; a malformed record lands in the dead-letter topic and the partition moves
  on.

## 6. Security and data

- Each service authenticates to Kafka with its own SCRAM user and can touch only its ACLs.
- Event `data` carries only what consumers need; health data only when a consumer needs it,
  listed per topic in the README; never in keys, headers or topic names.
- Erasure: delete (or anonymise) at the owner → `DELETED` and tombstone; compaction removes the
  key after `delete.retention.ms`; consumers remove their copy on the tombstone. Copies elsewhere
  expire on their own clocks: published outbox rows after 7 days, domain-event topics after 7 days,
  dead-letter topics after 14 days. The README states these periods as the erasure delay.
- The UI is internal and read-only in production.

## 7. Testing and delivery

Tests (Testcontainers Kafka and Postgres, both stacks):
- outbox: the row commits with the change and disappears with a rollback;
- relay: in commit order per key; only one of two instances relays, and the other takes over when
  the leader's connection closes; Kafka down, then up: all sent; a send failing mid-batch marks
  only the prefix and the topic still ends at the newest version per key; no transaction is open
  during sends; a crash between send and mark sends again and the consumer's state is unchanged;
- consumer: newer applied, older and duplicate ignored, two events of one key at once end at the
  higher version, `DELETED` then an older `UPDATED` stays deleted, a tombstone never removes a
  live row; the reactive listener runs on a container thread, not a Reactor thread;
- errors: the database down pauses and recovers with nothing in the dead-letter topic; a malformed
  record reaches the dead-letter topic after 3 attempts with the error class header and without
  the exception-message and stack-trace headers;
- tracing: a request's `traceId` and `userId` appear on the consumer's log line for its event;
- contract: each public-view record's JSON is pinned by a test against a checked-in example;
- republish writes every live entity once;
- `scripts/build-messaging.sh` (or a mode of the build script): compose up, the smoke of §5.8,
  down. The Strimzi manifests are validated with `kubectl --dry-run=client` against the CRDs where
  available, and linted otherwise.

## 8. Failure modes

| Failure | What happens |
|---|---|
| Kafka down | requests still commit; the outbox grows; the backlog metric rises; all sent in order when Kafka returns |
| The relay instance dies | its lock connection closes; another instance takes the lock on its next round |
| A send fails mid-batch | only the acknowledged prefix is marked; the rest go next round, in order |
| A publisher sends the same event twice | consumers ignore it (version) |
| Consumer's database down | the partition pauses and retries; nothing skipped, nothing dead-lettered |
| A poison record | 3 attempts, dead-letter topic, alert; the partition moves on |
| A consumer away longer than 7 days | may miss tombstones: rebuild its view (§5.4) |
| A topic lost or a new `v2` | republish from the owner (§5.3) |
| A broker lost (production) | replication 3, `min.insync.replicas=2`: writes continue |

## 9. Left to the builder

- Exact Spring Kafka and Boot property names, and whether Boot 4.1 manages `spring-kafka`'s
  version (expected; `spring-kafka` 4.2.x, `kafka-clients` 4.x).
- The advisory lock id scheme (stable per service).
- The JSON mapper settings for the public-view records (Boot's `JsonMapper`, ISO dates).
- How the compose topic initialiser reads the `KafkaTopic` files.
- Kafka UI configuration details.

## 10. My calls (for Tanvir to check)

1. **An in-service polling relay, one active instance per service** (a session advisory lock on
   a dedicated connection), not Debezium; sends happen outside any transaction and only the
   acknowledged prefix is marked, so order per key holds on the topic.
2. **The change port is called explicitly by the application service**, with a test per writing
   use case, rather than hidden inside the persistence adapter (adapters do not call each other).
3. **Published entities get a `version` column as a publish counter, not optimistic locking**:
   incremented in every write statement, carried by the domain object; no 409, no ETag.
4. **The version check is the upsert's `where` clause**, so concurrent and reordered events are
   safe without locks.
5. **`DELETED` keeps a marker with the version until the tombstone**, so a late older event cannot
   resurrect a row.
6. **Transient errors retry forever in place; poison records go to a dead-letter topic after 3
   attempts.** No retry topics (they reorder and flood when the database is down).
7. **JSON with CloudEvents headers, no schema registry**; contracts pinned by tests; breaking
   changes get a new topic version.
8. **`delete.retention.ms` 7 days**: a consumer away longer rebuilds.
9. **Strimzi on Kubernetes for production; compose for development and demos only**; Swarm
   production Kafka not covered.
10. **SCRAM users with ACLs per service**, passwords from Strimzi Secrets.
11. **Kafka UI (kafbat), internal, read-only in production.**
12. **The demos' `appointment` publishes its appointments and a new `reporting` service keeps a
    copy**; the existing patient and doctor ownership stays untouched.
13. **Republish as a run mode of the service**, not an HTTP endpoint.
14. **Decision id P50.**
15. **Reactive listeners block on their container thread**: one scoped exception to the
    no-`block()` rule, in `adapter/in/messaging/` only, so both stacks process a partition in order
    and pause on errors; Spring Kafka's `Mono`-returning listeners are not used.
16. **The read model goes through the hexagon like any data**: listener → inbound use case →
    out-port → persistence adapter; `outbox_event` and `*_view` tables are stated exceptions to the
    table rules.
17. **The producer span's parent is the request's stored context**, so the consumer continues the
    request's trace.
18. **One-node environments override topic replicas and `min.insync.replicas` to 1**; the topic
    files keep production values.
19. **Dead-letter records carry the error class only**; the exception message and stack trace are
    excluded.

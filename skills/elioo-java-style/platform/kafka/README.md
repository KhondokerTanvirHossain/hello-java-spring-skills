# platform/kafka

Kafka for the event messaging of GUIDE §16: Strimzi manifests for Kubernetes, a compose file for
development and demos, a read-only Kafka UI, and the dead-letter replay script. Services never create
topics; the files here do. Kafka Connect, for analytics through CDC (GUIDE [§19](../../guide/19-analytics.md), `../analytics/`), runs
beside it: its image, its compose service and its Strimzi resources are here.

Pinned versions (decisions P50): Kafka 4.2.2 (`apache/kafka:4.2.2`, the same image in every test and
compose file), Strimzi 1.3.1 (CRDs `kafka.strimzi.io/v1`; KRaft and node pools are the only mode),
Kafka UI `ghcr.io/kafbat/kafka-ui:v1.5.1`, `mikefarah/yq:4.54.3` (the Docker Hub tag has no `v`).

## What runs where

| Where | What | Files |
|---|---|---|
| Kubernetes, production | 3 combined controller+broker nodes, TLS listener 9093 with SCRAM-SHA-512, `simple` ACLs, topic and user operators, JMX metrics, Kafka Exporter (consumer lag), read-only Kafka UI (ClusterIP, no Ingress, a login, a NetworkPolicy that admits no pod: port-forward only) | `strimzi/` |
| Kubernetes, one node | the same, 1 node, every topic on 1 replica with `min.insync.replicas` 1 | `strimzi/one-node/` |
| Compose | one KRaft node (plain text, no authentication), the topics created from `strimzi/topics/`, the UI, Kafka Connect | `compose.yml`, `compose/`, `connect/` |
| Kubernetes, Connect | the `KafkaConnect` `elioo-connect` (2 replicas, 1 on one node), its login and ACLs, its storage topics, the RBAC for its secrets | `strimzi/connect/`, `strimzi/users/kafka-connect.yaml`, `strimzi/topics/connect.*` |

Compose: build the Connect image first (`bash scripts/build-connect-image.sh` from the repository root,
below: `kafka-connect` runs `elioo-kafka-connect:local` and compose cannot build it), then
`docker compose -f compose.yml up -d`; for Kafka without Connect,
`docker compose -f compose.yml up -d kafka kafka-topics kafka-ui`. Services reach Kafka at `kafka:9092` inside the network
and at `localhost:${KAFKA_PORT:-9094}` from the host; the UI is at `localhost:${KAFKA_UI_PORT:-8085}`.
`kafka-topics-render` (yq) turns every file in `strimzi/topics/` into one line `name partitions
key=value,...` with `min.insync.replicas` set to 1, and `kafka-topics` creates them with one replica,
so the topic settings have one source. `check-manifests.sh` renders both kustomizations (and runs
`kubeconform -strict` against the Strimzi CRDs when it is installed).

## Topics

| Topic | Owner | Kind | Partitions | Retention | `data` fields |
|---|---|---|---|---|---|
| `appointment.appointment.v1` | appointment | data, compacted | 6 | latest per key; every record kept at least 7 d before compaction; tombstone kept 7 d | `appointmentId`, `doctorId`, `patientId`, `startsAt`, `status`. Ids and times only: no names, no notes, no health data. `change`: `CREATED`, `CONFIRMED`, `DECLINED`, `CANCELLED` (and `DELETED`, with `data` null) |
| `reporting.dlt.appointment.appointment.v1` | reporting | dead letter | 6 | 14 d | the failed record unchanged, plus the error class header |
| `analytics.dlt.platform.tenant.v1` | analytics (with tenancy) | dead letter | 6 | 14 d | the failed tenant record unchanged, plus the error class header |
| `appointment.reminder-due.v1` | appointment | domain event (example only) | 6 | 7 d | none defined; copy it for a real event, delete it when no service publishes it |
| `appointment.audit.v1` | appointment | audit | 3 | 7 d | the audit event of GUIDE §17, keyed `entityType:entityId` |
| `gateway.activity.v1` | gateway | activity | 6 | 3 d | one record per request (GUIDE §7): `time`, `userId`, `method`, `route`, `status`, `durationMs`, `traceId`, `clientIp`, `appVersion`, `platform`, `gatewayInstance` (and `tenantId` with tenancy). No bodies, query strings or headers |
| `platform.tenant.v1` | tenant-registry | data, compacted | 6 | latest per key; every record kept at least 7 d before compaction; never tombstoned | the tenant record (GUIDE §18): `id`, `name`, `modes`, `identity`, `hosts`, `placements`, `status`, `plan`, `offboarding`, `limits`, `updatedAt` |
| `platform.tenant-migration.v1` | each tenancy service's migrator | domain event | 6 | 7 d | one migration report per tenant schema (GUIDE §18), key `<slug>:<service>` |
| `platform.tenant-command.v1` | tenant-registry | domain event | 6 | 7 d | a command to the services holding a tenant (`export`, `remove-audit`, GUIDE §18), key slug |
| `platform.tenant-command-result.v1` | each service that answers a command | domain event | 6 | 7 d | the answer to a command (GUIDE §18), key `<slug>:<service>` |

Data topics: `cleanup.policy=compact`, 3 replicas, `min.insync.replicas=2`,
`delete.retention.ms=604800000`, `min.compaction.lag.ms=604800000` (so a consumer away up to 7 days
still reads a key's `DELETED`, not only its tombstone). Domain events: `delete`,
`retention.ms=604800000`. Dead letters: `delete`, `retention.ms=1209600000`, named
`<consumer>.dlt.<source topic>`, same partition count as the source. Audit (`<service>.audit.v1`, 3
partitions) and activity (`gateway.activity.v1`, 6 partitions, `retention.ms=259200000`): `delete`,
3 replicas, `min.insync.replicas=2`. A listed health-data field would
have to be named in this column; today none exists.

## Kafka Connect (analytics, P52)

One image, `elioo-kafka-connect:local` (env `CONNECT_IMAGE`), serves compose and Strimzi: the Strimzi
Kafka base `quay.io/strimzi/kafka:1.3.1-kafka-4.2.2` (the brokers' Kafka version), the Debezium
`3.7.1.Final` Postgres source and JDBC sink plugins (SHA-256 checked, `connect/Dockerfile`) and the
platform's SMT jar. Build it with `bash scripts/build-connect-image.sh [--test] [--image TAG]` from the
repository root: it tests and packs `platform/analytics/smt/` in a scratch copy, then builds the image
(about 800 MB; it refuses under 5 GB free). It needs Java 25, Docker, rsync and a Gradle 9
distribution in `~/.gradle/wrapper/dists`. `scripts/build-demo-images.sh` builds it with the other
platform images.

- Compose: the `kafka-connect` service reads `connect/connect-distributed.properties` and serves the
  REST API on `localhost:${CONNECT_PORT:-8083}`. `connect/register-connectors.sh <dir>` PUTs every
  rendered `*.json` (from `platform/analytics/render-connector.sh`) and waits until each connector and
  task is `RUNNING` (`CONNECT_URL` overrides the address; `CONNECT_WAIT_SECONDS`, default 180, bounds
  the wait); it needs curl and jq. Secrets are files in `connect/secrets/`
  (git-ignored, or the directory `CONNECT_SECRETS_DIR` names; mounted at `/opt/kafka/external-configuration/analytics/`; `../analytics/compose/secrets/` holds the local `system.properties` and `sink.properties`), read by the `file` config
  provider: `<service>.properties` (`cdc.password`), `system.properties` (`hmac.key`) and
  `sink.properties` (`sink.password`).
- Kubernetes: `strimzi/connect/kafka-connect.yaml`. The worker logs in as KafkaUser `kafka-connect`,
  trusts the cluster CA and reads secrets with the `secrets` config provider
  (`${secrets:<namespace>/<secret>:<key>}`); `strimzi/connect/rbac.yaml` lets `elioo-connect-connect`
  `get` exactly those Secrets, its own login Secret `kafka-connect` and the cluster CA
  `elioo-kafka-cluster-ca-cert`. Connectors are `KafkaConnector` resources
  (`render-connector.sh --format strimzi`).
- Topics: `connect.configs` (1 partition), `connect.offsets` (25), `connect.status` (5), all compacted;
  the `cdc.*` topics of each service are declared with that service's allowlist.
- A rendered config never holds a key: only a reference to the secrets `analytics-hmac` (key `key`),
  `analytics-sink` (key `password`) and `analytics-cdc-<service>` (key `password`).
- Postgres behind a source connector: on CloudNativePG or managed Postgres set `slot.failover=true`
  (`CDC_SLOT_FAILOVER=true` at render time) so the replication slot survives a failover (A§5.1).

## Adding a topic, a user, a consumer

- Topic: copy a file in `strimzi/topics/`, set `metadata.name` and `spec.topicName` to the same
  `<service>.<entity>.v<n>`, keep the values of its kind, add it to `strimzi/kustomization.yaml` and
  `strimzi/one-node/kustomization.yaml`, and add its row above. `check-skill.sh platform` fails when
  a value drifts. Apply it, and the publisher's ACL, before the publisher runs with
  `MESSAGING_ENABLED=true`: a row Kafka refuses holds up the service's whole outbox (`GO-LIVE.md`,
  Runbook).
- User: copy a file in `strimzi/users/`, one per service. A publisher gets Write and Describe on its
  topic prefix. Add it to both kustomizations.
- Consumer: on its user, add Read and Describe on the topic it consumes, Read on its group (the
  group id is `spring.application.name`), and Write and Describe on its `<consumer>.dlt.` prefix;
  add the dead-letter topic file for each source topic.

## Rebuilding a consumer's copy

1. Stop the consumer.
2. `TRUNCATE <view>;`
3. `kafka-consumer-groups.sh --bootstrap-server <b> --reset-offsets --to-earliest --group <service> --topic <topic> --execute`
4. Start it. It applies each record by version and ends at the topic's state.

A consumer away longer than 7 days (`min.compaction.lag.ms` and the tombstone retention) must rebuild
this way. If the topic was lost or its `data` changed, the owner republishes first
(`--elioo.messaging.republish=<topic>`).

## Replay or republish

`dlt-replay.sh <dead-letter-topic> [--key <id>] [--yes] [--bootstrap <host:port>]` copies dead letters
back to the source topic once the cause is fixed. It needs the Kafka command-line tools
(`KAFKA_BIN`, default `/opt/kafka/bin`) and, on a secured cluster, `KAFKA_CLIENT_PROPERTIES`.
`--bootstrap` defaults to `localhost:9092`, the address inside the `kafka` container; from the host
against compose pass `--bootstrap localhost:9094`.

- Domain-event topics (not compacted): replay is fine.
- Compacted data topics: a replayed old record becomes the newest offset of its key, and a later
  rebuild would restore stale state. The script exits 2 and prints the alternative unless both
  `--key` and `--yes` are given. Republish from the owner instead; replay only a single key you
  checked. With `--key`, only that key's newest dead letter is replayed.
- The source topic's `cleanup.policy` must be readable; if the describe fails the script exits 1
  (`cannot read cleanup.policy of <topic>`) instead of replaying.
- Only the original record is replayed: its key, value (a tombstone stays a tombstone) and its own
  headers (`ce_*`, `content-type`, `traceparent`, `baggage`). The `kafka_dlt-*` bookkeeping headers are
  dropped. A record that cannot be copied exactly (a control character in a header or value) makes the
  script exit 1 with `refused: ...` before anything is written.

## Erasure delays

Deleting at the owner publishes `DELETED` and a tombstone. Copies elsewhere expire on their own
clocks: published outbox rows 7 d, a data topic's older records of a key 7 d (then compacted),
tombstones 7 d after that, domain-event topics 7 d, dead letters 14 d.

# platform/analytics

The analytics pipeline's platform side (P52, GUIDE [§19](../../guide/19-analytics.md), spec `docs/superpowers/specs/2026-12-08-analytics-cdc-design.md`): each
service database streams the allowlisted columns of its allowlisted tables through Debezium and Kafka into one separate
Postgres, `analytics`, where an analytics service builds reports. This directory holds what renders and checks that
pipeline; Kafka Connect itself is in `../kafka/` (the image, the compose service, the Strimzi resources).

## What runs where

| Where | What | Files |
|---|---|---|
| A service's database | Postgres 17, `wal_level=logical`. The service's migrator creates the login `cdc_<service>`, the publication `analytics_<service>` (column lists), the column-level grants and the heartbeat row; Debezium creates the slot | `k8s/source-database-settings.yaml`; the kit's `CdcPublication` |
| Kafka Connect | Debezium source connector `analytics-source-<service>[-<alias>]` with the platform's SMTs (`unwrap`, `tenant`, `keep`, `hash`, `route`), and the sink connector `analytics-sink-<service>` | `../kafka/`, `smt/`, `render-connector.sh` |
| Kafka | `cdc.<context>.<table>`, `cdc.<context>.cdc_heartbeat`, `cdc.signal.<service>` (7 days); `cdc.heartbeat.<service>` (1 day) | declared with each service's allowlist |
| The analytics database | Postgres 17, schemas `raw` and `report`, four roles | `compose.yml`, `compose/init-analytics.sql`, `k8s/analytics-cluster.yaml` |
| The analytics service | refreshes `report` from `raw`, serves it on the `analytics-viewer` and `analytics-admin` routes | `../../templates/common/analytics/` |
| Monitoring | five alerts | `k8s/prometheus-rules.yaml` |

## Files

| File | What |
|---|---|
| `render-connector.sh`, `render_connector.py` | renders the source and sink connectors from an allowlist (`--format json` for compose, `strimzi` for Kubernetes); `tests/render-test.sh` checks it against `tests/golden/` |
| `smt/` | `HmacHash`, `TenantId`, `KeepStoredValues` (one jar, in the Connect image) |
| `compose.yml` | `analytics-postgres` (`postgres:17-alpine`, database `analytics`, created by the login `elioo`, then owned by `migrator_analytics`, port `127.0.0.1:${ANALYTICS_POSTGRES_PORT:-5437}`) |
| `compose/init-analytics.sql` | the four roles: `migrator_analytics` (owns the database, the schemas and the report tables: a migrate deploy works only on a database its migrator owns, R-8b), `raw_owner` (NOLOGIN, owns raw tables, no `CREATE` on `raw`), `sink_analytics` (member of `raw_owner`: can add columns, never create a table), `app_analytics` (owns nothing). Local passwords equal the login names |
| `compose/secrets/` | `system.properties` (`hmac.key`, local only) and `sink.properties` (`sink.password`). A demo adds `<service>.properties` (`cdc.password`) beside them and points `CONNECT_SECRETS_DIR` at the directory |
| `pull-allowlist.sh <source allowlist> <analytics resources dir> <service>` | copies a source's allowlist to `analytics/allowlists/<service>.v<version>.yaml` and prints the `sources.yaml` lines |
| `k8s/` | the CloudNativePG `Cluster` for analytics, the settings a service database needs, the alert rules, and a Strimzi render of the demo allowlist for reference (`connectors/`) |
| `tests/pipeline.sh [--tenancy]` | the end-to-end proof, below |
| `GO-LIVE.md` | the checklist and the runbook |

Where each part is explained in the guide: [the allowlist](../../guide/19-analytics.md#the-allowlist) (what leaves, hashing,
the lock), [the source database](../../guide/19-analytics.md#the-source-database) (publication, login, heartbeat),
[the pipeline](../../guide/19-analytics.md#the-pipeline) (connectors, SMTs, `render-connector.sh`),
[with tenancy](../../guide/19-analytics.md#with-tenancy), [the analytics service](../../guide/19-analytics.md#the-analytics-service),
[the deploy order](../../guide/19-analytics.md#deploy-order) and [operations](../../guide/19-analytics.md#operations).

## Secrets

A rendered connector holds references, never values. In compose the `file` config provider reads
`/opt/kafka/external-configuration/analytics/<file>.properties` (mounted from `CONNECT_SECRETS_DIR`, default
`../kafka/connect/secrets`); on Kubernetes the `secrets` provider reads `${secrets:<namespace>/<secret>:<key>}`.
The HMAC system key is base64 of at least 32 bytes; with tenancy a tenant's key is `HMAC-SHA256(systemKey, tenantId)`
and a value hashes to the lowercase hex `HMAC-SHA256(key, text)`.

## Rendering the connectors

`render-connector.sh <allowlist> <service> <context> [--tenancy] [--database <alias>] [--format json|strimzi] [--out <dir>]`
takes the connection values from the environment:

| Variable | Default | What |
|---|---|---|
| `CDC_DB_HOST` | `postgres` | the source database's host |
| `CDC_DB_PORT` | `5432` | its port |
| `CDC_DB_NAME` | the service's name with each `-` as `_` (`health-record` is `health_record`) | the source database's name |
| `ANALYTICS_DB_HOST` | `analytics-postgres` | the analytics database's host (the sink) |
| `KAFKA_BOOTSTRAP` | `kafka:9092`, or `elioo-kafka-kafka-bootstrap:9093` with `--format strimzi` | the signal consumer's brokers |
| `K8S_NAMESPACE` | `kafka` | where the Secrets are (`--format strimzi`) |
| `CDC_SLOT_FAILOVER` | `false` | `true` on CloudNativePG or a managed database with failover slots |

With `--database <alias>` (a tenant's own database; not `main`) `CDC_DB_HOST` and `CDC_DB_NAME` are required: the host
and database of `elioo.tenancy.databases.<alias>.jdbc-url`. The defaults are the main database's, and a source rendered
with them would stream the main database a second time and never the alias's, so the renderer exits 2 without them. It
also exits 2 for a name outside the platform's rules: the service `[a-z][a-z0-9-]{0,58}` and not `platform` or `tenant`,
the context `[a-z][a-z0-9_]{0,24}`, the alias `[a-z][a-z0-9-]{0,30}`.

## Deploy order for a change (A§6a)

1. The source service's migrator updates the publication (and the grants).
2. The analytics migrator updates `raw`.
3. The analytics pipeline applies the connector update.
4. For a new column, an incremental snapshot of that table (`cdc.signal.<service>`, `execute-snapshot`).

`schema.evolution=basic` makes a wrong order harmless for the column itself: it arrives late at worst. Values written
to a new column before the connector update are restored by the step 4 snapshot. The analytics
service's repository holds the connector configs, the `raw` DDL and `sources.yaml`; each source service publishes its
allowlist as a file and a version, and `pull-allowlist.sh` copies it in.

## The pipeline proof

`bash tests/pipeline.sh [--tenancy]` runs the whole path with real components: a source Postgres 17 (`wal_level=logical`,
`max_slot_wal_keep_size=1GB`) holding a fixture equivalent to a migrated service (schema `appointment`, or `t_acme` and
`t_north_east`; `platform.cdc_heartbeat`; the login `cdc_appointment`; the publication with column lists), Kafka, Kafka
Connect with Debezium 3.7.1 and the platform SMTs, the Debezium JDBC sink and the analytics Postgres with the raw DDL of
the analytics service template. The connectors are rendered by `render-connector.sh`, never written by hand.

| Check | Proves |
|---|---|
| `snapshotReadsOnlyAllowlistedColumns` | rows that exist before the connector starts arrive, and the start log has no `permission denied` |
| `insertArrivesWithin60s` | a new source row is in `raw` within 60 s |
| `unlistedColumnNeverLeaves` | an unlisted column (`reason`) is not a raw column and in no topic message |
| `patientIdIsHashed` | `patient_id` equals the HMAC computed independently with the local key, and differs from the source id |
| `updateArrives`, `softDeleteKeepsRow` | updates and the source's own soft delete reach `raw` |
| `hardDeleteKeepsStoredValues` | a hard delete sets `__deleted` and leaves the stored `doctor_id`, `starts_at` (R1) |
| `heartbeatFlows` | `raw.appointment_cdc_heartbeat.beat_at` is within 90 s of now |
| `addedSourceColumnBecomesNullableRawColumn` | a column added at the source and to the allowlist becomes a nullable raw column |
| `sinkCannotCreateTables` | a topic for an unknown table fails the sink task, the table is not created, and the log says `permission denied for schema raw` |
| `incrementalSnapshotViaKafkaSignal` | a table added to the publication and connector is copied by a signal on `cdc.signal.appointment`; no signal table is needed (R3) |
| `slotCapIsSet` | `max_slot_wal_keep_size` is `1GB` |
| `tenantIdOnKeyAndValue`, `tenantHashesDiffer` (`--tenancy`) | rows of two tenants land in one raw table with their `tenant_id` on key and value, and the same patient id hashes differently per tenant |

It needs docker compose, `curl`, `jq`, `python3` with PyYAML, and the image `elioo-kafka-connect:local`
(`bash scripts/build-connect-image.sh`: Java 25, Docker, rsync and a Gradle 9 distribution in
`~/.gradle/wrapper/dists`). It starts no host port except three on `127.0.0.1`
(`PIPELINE_CONNECT_PORT` 18083, `PIPELINE_KAFKA_PORT` 19094, `PIPELINE_ANALYTICS_PORT` 15437), refuses under 5 GB of free
disk, takes about 2.5 minutes, and removes its stack and volumes on exit (`PIPELINE_KEEP=1` keeps them for debugging).
Compose project `elioo-analytics-pipeline`.

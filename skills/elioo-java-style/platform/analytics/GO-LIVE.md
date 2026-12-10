# Go-live checklist and runbook: analytics through CDC (P52)

The design is GUIDE [§19](../../guide/19-analytics.md), operations in [§19 Operations](../../guide/19-analytics.md#operations). Do `../kafka/GO-LIVE.md` first (Kafka and Kafka Connect). Deploy order for a change, always: the source service's migrator
(publication and grants), then the analytics migrator (`raw`), then the pipeline (connectors), then, for a new column, an
incremental snapshot of that table.

## Checklist

- [ ] **The analytics database.** Create the Secrets `analytics-role-migrator`, `analytics-role-sink` and
      `analytics-role-app` (`kubernetes.io/basic-auth`: `username` is the role name, `password` a generated value) in the
      database's namespace, then `kubectl apply -f k8s/analytics-cluster.yaml`. Wait until the `Cluster` `analytics` is Ready.
- [ ] **The role grants and the database's owner.** The cluster creates the four roles, and the
      database `analytics` is created owned by `migrator_analytics` (`bootstrap.initdb.owner: migrator_analytics` in
      `k8s/analytics-cluster.yaml`, its password the Secret `analytics-role-migrator`). The migrate deploy only works on a
      database its migrator owns (R-8b): on any other it exits 1, "permission denied for schema public". What else the local
      script holds runs once, as the superuser: `kubectl cnpg psql analytics -- -d analytics < compose/init-analytics.sql`
      (the script goes in on stdin, because the psql runs inside the pod and cannot open a local file). It is safe to run
      again, leaves the roles and their passwords alone, makes `migrator_analytics` the owner of the database if it is not
      (`ALTER DATABASE ... OWNER TO`) and a member of `raw_owner`. Check: `SELECT pg_get_userbyid(datdba) FROM pg_database
      WHERE datname = 'analytics';` says `migrator_analytics`. Never use the local passwords (they equal the login names)
      anywhere else.
- [ ] **The Kafka Secrets** (Kafka namespace, see `../kafka/GO-LIVE.md`): `analytics-hmac` (key `key`: base64 of at least
      32 random bytes, `openssl rand -base64 32`), `analytics-sink` (key `password`: the same value as
      `analytics-role-sink`) and, per service, `analytics-cdc-<service>` (key `password`: that service's `cdc_<service>`
      login). Keep the HMAC key where it can be recovered: losing it makes every hash unreproducible.
- [ ] **Each source service's database** has the settings of `k8s/source-database-settings.yaml`:
      `wal_level=logical` (a restart of that database), `max_slot_wal_keep_size=8GB`, `sync_replication_slots=on`,
      `hot_standby_feedback=on`. Postgres 17 or later. Check with `SHOW wal_level;`.
- [ ] **The source service's migrator** has run with `ANALYTICS_CDC_PASSWORD` set to the `analytics-cdc-<service>` value: the
      login `cdc_<service>`, the heartbeat row, the grants and the publication `analytics_<service>` exist. Check:
      `SELECT * FROM pg_publication_tables WHERE pubname = 'analytics_<service>';` lists exactly the allowlisted tables with
      their columns (`attnames`).
- [ ] **The analytics service's migrator** has run: `raw` and `report` exist, each raw table is owned by `raw_owner`, and the
      sink can write them.
- [ ] **The topics** of the service's allowlist (`cdc.<context>.<table>`, `cdc.<context>.cdc_heartbeat`,
      `cdc.signal.<service>`, `cdc.heartbeat.<service>`) are applied. Connect never creates a topic.
- [ ] **The connectors:** `render-connector.sh <allowlist> <service> <context> --format strimzi --out <dir>` (with
      `CDC_DB_HOST`, `ANALYTICS_DB_HOST`, `K8S_NAMESPACE` set, `CDC_SLOT_FAILOVER=true` on CloudNativePG or a managed
      database that supports failover slots, `--tenancy` for a tenancy service), apply, and check each `KafkaConnector`
      is `Ready`. The first start takes the initial snapshot (`snapshot.mode=when_needed`).
- [ ] **The alerts:** `kubectl apply -f k8s/prometheus-rules.yaml`. Check Prometheus reads `kafka_connect_connector_state`,
      `kafka_connect_task_state`, `pg_replication_slots_pg_wal_lsn_diff` (postgres_exporter) or
      `cnpg_pg_replication_slots_pg_wal_lsn_diff` (CloudNativePG; the alert matches both), `kafka_consumergroup_lag` and
      `elioo_analytics_raw_lag_seconds`; an alert on a metric that does not exist never fires.
- [ ] **A first check:** insert a row in a source table, and see it in `raw.<context>_<table>` within a minute;
      `SELECT beat_at FROM raw.<context>_cdc_heartbeat` is under 2 minutes old.

## Runbook

In the commands, `$CONNECT` is Connect's REST address (`http://localhost:8083` in compose, a port-forward of the
`elioo-connect-connect-api` Service on Kubernetes), `<service>` the source service and `<context>` its raw prefix. On
Kubernetes each connector is a `KafkaConnector`; the REST calls below also work there for reading, but Strimzi reconciles each connector toward its resource, so change configs, stop
and resume in the `KafkaConnector` (`spec.state`: `running`, `paused`, `stopped`). A connector stopped through REST can be put back
to `running` by the operator before the next step; never stop or resume through REST on Kubernetes.

### Restart a failed connector

1. See which part failed: `curl -s $CONNECT/connectors/analytics-source-<service>/status | jq`. The `trace` names the cause.
2. Fix the cause (the database or Kafka down, a wrong password, a denied grant).
3. Restart the failed parts: `curl -X POST "$CONNECT/connectors/<name>/restart?includeTasks=true&onlyFailed=true"`. On
   Kubernetes: `kubectl annotate kafkaconnector <name> strimzi.io/restart=true` (and `strimzi.io/restart-task=0` for task 0).
4. Wait until the connector and every task report `RUNNING`.

A stopped source connector loses nothing: its changes wait in the slot's WAL and a restart resumes where it left off. Watch
the alert `AnalyticsSlotWalRetained`: if the slot is invalidated at `max_slot_wal_keep_size`, use *Rebuild raw*.

### Re-snapshot a table

Use it when a table's copy in `raw` is wrong or incomplete, or after adding a table. Send an incremental snapshot signal on
`cdc.signal.<service>`; the message key is the connector's `topic.prefix`, which is the service name:

```bash
echo '<service>#{"type":"execute-snapshot","data":{"data-collections":["<schema>.<table>"],"type":"INCREMENTAL"}}' \
  | kafka-console-producer.sh --bootstrap-server <bootstrap> --topic cdc.signal.<service> \
      --property parse.key=true --property 'key.separator=#'
```

`<schema>` is the context name, or, with tenancy, each tenant's schema (`t_acme.<table>`; list every tenant's table). The
snapshot copies in chunks while the stream continues, and the sink's upsert makes a copied row and a streamed row of the
same key converge. A row that was deleted at the source while `raw` was wrong stays in `raw` as it was: to drop it, *Rebuild
raw*. On a secured cluster add `--producer.config <client.properties>`.

### Drop and re-create a slot

For a slot that is stuck, invalidated or lost (a failover without failover slots).

1. Stop the connector, so the slot is no longer active: `curl -X PUT $CONNECT/connectors/analytics-source-<service>/stop` (compose);
   on Kubernetes set `spec.state: stopped` on the `KafkaConnector` and wait until it reports stopped.
2. On the source database: `SELECT pg_drop_replication_slot('analytics_<service>');` (a slot of another database of the
   service is `analytics_<service>_<alias>`). Check it is gone: `SELECT slot_name, active, wal_status FROM pg_replication_slots;`.
3. A new slot means a gap in the changes, and rows deleted during the gap would survive. Go on with *Rebuild raw*, from its
   step 2 (the connector is already stopped).

### Rebuild raw

For a lost or invalidated slot, a gap in the changes, a wrong copy, or a new HMAC key. `raw` is a copy, so it can be thrown
away; the source keeps the truth.

1. Stop the source connector: `curl -X PUT $CONNECT/connectors/analytics-source-<service>/stop` (compose); on Kubernetes set
   `spec.state: stopped` on the `KafkaConnector`. (The sink can keep running.)
2. Truncate the affected raw tables first, so rows deleted during the gap do not survive the new snapshot. As the migrator or
   the database owner: `TRUNCATE raw.<context>_<table>[, ...];`. Keep `raw.<context>_cdc_heartbeat` in the list: it refills
   within a minute. Rebuild only the tables of this one service.
3. Delete the connector's offsets, or drop its slot (*Drop and re-create a slot*), or both. Without an offset or a slot the
   connector takes a new snapshot (`snapshot.mode=when_needed`): `curl -X DELETE $CONNECT/connectors/analytics-source-<service>/offsets`
   (compose). On Kubernetes, with the connector at `spec.state: stopped`:
   `kubectl annotate kafkaconnector analytics-source-<service> strimzi.io/connector-offsets=reset -n <namespace>`. The annotation
   stays until the reset succeeds; check that `kubectl get kafkaconnector analytics-source-<service> -o jsonpath='{.metadata.annotations}'`
   no longer lists it (`listOffsets` with a ConfigMap shows an empty `offsets` list).
4. Resume: `curl -X PUT $CONNECT/connectors/analytics-source-<service>/resume` (compose); on Kubernetes set `spec.state: running`. The connector takes the snapshot, creates the
   slot again if it was dropped, and streams.
5. Check: the row counts of `raw.<context>_<table>` against the source, and the heartbeat. The reports refresh by themselves
   from the re-ingested rows (`__ingested_at`); a report that kept stale numbers recomputes after
   `DELETE FROM report.refresh_state WHERE report = '<report>'` (a full re-read), run as the migrator.

### Add a table or a column

In this order (the deploy order), a table at a time:

1. The source service: add the table and its columns to `src/main/resources/analytics/allowlist.yaml`, listing the primary
   key. Add `hash:` for an id, or a reason for an identifying column. Raise the `version` for removing a column from the allowlist, a
   rename or an un-hash. A column added in a tenant changeset may be added to the allowlist in the same release.
   **Dropping or retyping a published column takes two releases** (Postgres refuses to drop or retype a column the publication
   lists, and the migrate step runs after the changelogs): release 1 removes it from the allowlist, raises the `version` and
   rewrites the lock; deploy it, then in release 2 drop or retype the column in the changelog. `AnalyticsAllowlistTest` refuses
   a changelog that does it in one.
2. The lock: `./gradlew analyticsAllowlistLock` writes `allowlist.lock`; commit it with the allowlist.
3. The migrator: deploy the source service. Its migrate run adds the table to the publication `analytics_<service>` and grants
   the login `cdc_<service>` the listed columns. Check `pg_publication_tables`.
4. The analytics side: `pull-allowlist.sh <the service's allowlist> <resources dir> <service>`, add the version to `accepts` in
   `sources.yaml`, add the raw table's changeset (a copy of an existing `create-raw-...-table.sql`, with the allowlist's columns
   and the four pipeline columns; owner `raw_owner`; `SELECT, DELETE` for `app_analytics`, `SELECT, INSERT, UPDATE` for
   `sink_analytics`), and deploy the analytics service: its migrator creates the table. The sink cannot create it.
5. Render the connectors again with the new allowlist and apply them (`register-connectors.sh <dir>` in compose; apply the
   `KafkaConnector` resources on Kubernetes). Apply the topic `cdc.<context>.<table>` before the sink starts reading it.
6. Signal the incremental snapshot for the table (*Re-snapshot a table*), by sending `execute-snapshot` on
   `cdc.signal.<service>` for that table: the existing rows arrive. New changes already stream.

A column added to a table that is already published follows the same order (source migrator, analytics migrator, connector
update) with no new topic, and it ends with step 6 as well: the sink adds the column as nullable (`schema.evolution=basic`),
but a value written to it before the connector update never streams unless the row changes again. The incremental snapshot of
that table restores those values.

### Rotate the HMAC key

A key change changes every hash, so `raw` would hold two kinds of hash for the same id. It is a rebuild:

1. Write down why; generate the new key (`openssl rand -base64 32`); store it as `analytics-hmac` (compose: `hmac.key` in
   `system.properties`).
2. Stop every source connector, and truncate the raw tables that hold a hashed column (*Rebuild raw*, steps 1 and 2).
3. Make the connectors read the new key: restart the connectors (resume re-reads the secret; Strimzi does not roll the Connect pods
   when a Secret read through a config provider changes). In compose restart the `kafka-connect` service.
4. Delete the offsets, resume, and check a hashed column against a value computed with the new key (the recipe is in
   `tests/pipeline.sh`, `expected_hash`).
5. The old key is not reused for anything.

Nothing outside `raw` holds a hash today; a report that stored one would have to be rebuilt too.

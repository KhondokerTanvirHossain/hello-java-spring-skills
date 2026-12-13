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
- [ ] **The migrator's rights.** The DBA has run the kit's addendum `db/analytics/bootstrap-analytics.sql` once per source
      database, as a superuser, after the tenancy bootstrap (or, without tenancy, once the migrator login exists): it gives
      the migrator `CREATE`, `CREATEROLE`, `REPLICATION` (alternative B of its header on a managed database) and
      `CONNECT` with the grant option.
- [ ] **The source service's migrator** has run with `ANALYTICS_ENABLED=true` (off by default, and then the step does
      nothing), `ANALYTICS_CDC_PASSWORD` set to the `analytics-cdc-<service>` value (and
      `ANALYTICS_REPLICATION_GRANT=<role>` on a managed database, `rds_replication` on AWS RDS): the
      login `cdc_<service>`, the heartbeat row, the grants (column-level `SELECT`, `CONNECT` on its own database) and the
      publication `analytics_<service>` exist. The step sets the password through the driver's `alterUserPassword`, which
      hashes it (SCRAM-SHA-256) before it is sent, so the cleartext never reaches the server's log. Check:
      `SELECT * FROM pg_publication_tables WHERE pubname = 'analytics_<service>';` lists exactly the allowlisted tables with
      their columns (`attnames`).
- [ ] **DBA hardening of the source cluster (once, by the DBA, after the migrators ran; the addendum script does not do it).** The CDC login is not
      a narrow login, whatever its column grants say: `REPLICATION` lets `cdc_<service>` create a replication slot with the
      `test_decoding` plugin and read **every column of every table** of any database it can connect to (the column-level
      `SELECT` limits only the snapshot, and the publication's column list limits only `pgoutput`). Two settings close that:
      (1) `REVOKE CONNECT ON DATABASE <db> FROM PUBLIC;` for every database of the cluster (a managed database does the same through its own setting), then `GRANT CONNECT` per login that needs it (every `app_*` and `migrator_*` login, the monitoring login); the migrator's step already grants
      `CONNECT` on its own database to `cdc_<service>` (the addendum gives the migrator `CONNECT ... WITH GRANT OPTION`, so
      it may), so after the revoke `cdc_<service>` reaches that one database and no other; (2) `pg_hba.conf` has **no
      replication entry for `cdc_*` except from the Connect hosts** (and none for `migrator_*`, which holds `REPLICATION`
      only to create the login). Check: `\du` shows `REPLICATION` only on the `cdc_*` logins and the migrators, and
      `psql -h <db> -U cdc_<service> -d <another database>` is refused.
- [ ] **The analytics service's migrator** has run: `raw` and `report` exist, each raw table is owned by `raw_owner`, and the
      sink can write them.
- [ ] **The topics** of the service's allowlist (`cdc.<context>.<table>`, `cdc.<context>.cdc_heartbeat`,
      `cdc.signal.<service>`, `cdc.heartbeat.<service>`) are applied. Connect never creates a topic.
- [ ] **The connectors:** `render-connector.sh <allowlist> <service> <context> --format strimzi --out <dir>` (with
      `CDC_DB_HOST`, `ANALYTICS_DB_HOST`, `K8S_NAMESPACE` set, `CDC_DB_NAME` when the database is not named as the
      service with each `-` as `_`, `CDC_SLOT_FAILOVER=true` on CloudNativePG or a managed database that supports
      failover slots, `--tenancy` for a tenancy service; README, "Rendering the connectors"), apply, and check each
      `KafkaConnector` is `Ready`. The first start takes the initial snapshot (`snapshot.mode=when_needed`). A tenant's
      own database gets one more source: render again with `--database <alias>` and that database's `CDC_DB_HOST` and
      `CDC_DB_NAME` (the renderer refuses the alias without them, because the defaults are the main database's).
- [ ] **The alerts:** `kubectl apply -f k8s/prometheus-rules.yaml`. Check Prometheus reads `kafka_connect_connector_state`,
      `kafka_connect_task_state`, `pg_replication_slots_pg_wal_lsn_diff` (postgres_exporter) or
      `cnpg_pg_replication_slots_pg_wal_lsn_diff` (CloudNativePG; the alert matches both), `kafka_consumergroup_lag`,
      `elioo_analytics_raw_lag_seconds` and `elioo_analytics_report_refresh_failures_total`; an alert on a metric that does not
      exist never fires. The Connect exporter (`platform/kafka/strimzi/connect/connect-metrics.yaml`) also exports Debezium's
      streaming metrics `debezium_postgres_streaming_millisecondsbehindsource`, `debezium_postgres_streaming_connected` and
      `debezium_postgres_streaming_totalnumberofeventsseen` (all lower case: the exporter sets `lowercaseOutputName`, and
      Prometheus names are case-sensitive; labels `server`, the topic prefix, which is the service, and
      `database`: `main`, or the alias of a tenant's own-database source): check they are scraped, one series per
      source connector, as the way to see how far behind the source a connector streams.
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
`cdc.signal.<service>`; the message key is the connector's `topic.prefix`, which is the service name. Every source
connector of the service acts on it, a tenant's own-database source (`--database <alias>`) included, because they share
the prefix; a signal cannot target one of them, and a connector skips a table its database does not have:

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
5. Reset the reports built from the truncated tables. A report refresh reads only rows ingested after its watermark, and
   `<report>_src` remembers where each source row was counted, so a row that was deleted during the gap would stay counted
   there even after a full re-read. As the migrator (the owner of the report tables):
   `TRUNCATE report.<report>, report.<report>_src, report.refresh_state;` (for the sample report `<report>` is
   `appointments_per_doctor_day`; `refresh_state` is shared, so every report re-reads its raw rows once, which is harmless
   because a refresh is idempotent; name every report's table and `_src` in the one statement). `TRUNCATE` is the right statement and
   `DELETE` is not: with tenancy the tables have forced row-level security whose only policy is for `app_analytics`, so a
   `DELETE` by the migrator deletes 0 rows, while `TRUNCATE` is not subject to row-level security. The next refresh (within
   `elioo.analytics.refresh-interval`) finds an empty watermark, reads every raw row and builds the report from scratch.
6. Check: the row counts of `raw.<context>_<table>` against the source, the heartbeat, and, after a refresh, the report
   against a count from the source.

### Detect an unplanned snapshot

`snapshot.mode=when_needed` snapshots again, silently, when the connector finds no usable slot or offset (the slot was
invalidated or lost in a failover without failover slots, or the offsets were deleted). Nothing fails, but a row that was
deleted at the source during the gap stays in `raw` and in the reports. Check after any slot loss or failover, and
whenever `AnalyticsConnectorNotRunning` or `AnalyticsSlotWalRetained` fired for a source (no alert reports a snapshot by
itself, because Postgres keeps no slot creation time to compare):

- Debezium's snapshot metrics: `debezium.postgres:type=connector-metrics,context=snapshot,server=<topic.prefix>`, with
  `,database=<alias>` for a tenant's own-database source (JMX, `SnapshotCompleted`, `SnapshotRunning`, `SnapshotDurationInSeconds`); a completed snapshot nobody planned is the sign.
- The connector's log: `Snapshot step 1 - Preparing`.
- The slot: `SELECT slot_name, active, wal_status, restart_lsn FROM pg_replication_slots;` A `restart_lsn` that jumped far
  ahead of the one you last saw, or a `wal_status` of `lost`, means the slot was replaced.

Then rebuild: the planned path is *Rebuild raw* from its step 1 for that service's tables.

### Remove a tenant from analytics

With tenancy, on the registry's `removed` event the analytics service deletes that tenant's rows in `raw` and `report`.
The topics `cdc.<context>.<table>` are **shared by every tenant of the context**: the source's router merges every tenant
schema into one topic per table, and a tenant's own-database source writes to the same topics. A tenant's records sit in
every partition, between the other tenants' records. The topics are not compacted, and Kafka cannot delete one tenant's
records from them: `kafka-delete-records.sh` cuts a whole partition below an offset, every tenant's records with it.

Before the event (§19, tenant removal):

1. A tenant in the shared database: nothing to stop for the connector, which is one per database; stop writes for the tenant
   first, because a late change would write a raw row again after the delete, and the compacted `platform.tenant.v1`
   does not fire `removed` twice.
2. A tenant with a database of its own: stop and delete its source connector `analytics-source-<service>-<alias>`
   (`DELETE $CONNECT/connectors/...`; on Kubernetes delete the `KafkaConnector`), then drop its slot
   `analytics_<service>_<alias>` (*Drop and re-create a slot*, step 2). Without the drop the slot retains WAL for ever.
3. Drain the sink, so every record of the tenant is in `raw` before the delete. Once the tenant's writes have stopped,
   note `LOG-END-OFFSET` of each `cdc.<context>.*` partition, then wait until the sink's `CURRENT-OFFSET` has reached it
   on every one (the other tenants keep writing, so `LAG` itself may never be 0):

   ```bash
   kafka-consumer-groups.sh --bootstrap-server <bootstrap> --describe --group connect-analytics-sink-<service>
   ```

   Only then may the registry emit `removed`. On a secured cluster add `--command-config <client.properties>`.

The tenant's records then stay in the topics for their retention, **7 days** (`retention.ms: 604800000`), and age out.
That is the default, and it is safe: the sink read them before the delete and never reads a record twice, unless its
group's offsets are reset (do not reset them in those 7 days; *Rebuild raw* resets the source's offsets, not the sink's).

**Erasure at once**, only when the tenant's records must leave Kafka before the 7 days. It removes **every tenant's**
records from the topics, but only those the sink has already written, so nothing is lost: `raw` keeps them and *Rebuild
raw* re-snapshots, it never replays the topics. Never delete to the end offset: past the sink's offset are other tenants'
changes that `raw` has not seen, and the sink would resume after them without an error or an alert.

1. Stop every source connector of the service, the writers of `cdc.<context>.*`: `analytics-source-<service>` and each
   `analytics-source-<service>-<alias>` (on Kubernetes `spec.state: stopped` on each `KafkaConnector`; in compose
   `curl -X PUT $CONNECT/connectors/<name>/stop`). They lose nothing: their changes wait in the slots' WAL (watch
   `AnalyticsSlotWalRetained`).
2. Wait until the sink has read everything: the `--describe` above shows `LAG` 0 on every `cdc.<context>.*` partition.
3. Stop the sink `analytics-sink-<service>` the same way. Build the offsets file from the sink group's committed offsets
   (`CURRENT-OFFSET`, the fourth column), check that it lists every partition of every `cdc.<context>.*` topic, then
   delete:

   ```bash
   kafka-consumer-groups.sh --bootstrap-server <bootstrap> --describe --group connect-analytics-sink-<service> \
     | awk '$2 ~ /^cdc\.<context>\./ && $4 ~ /^[0-9]+$/ {
         printf "%s{\"topic\":\"%s\",\"partition\":%s,\"offset\":%s}", (n++ ? "," : ""), $2, $3, $4 }
         BEGIN { printf "{\"version\":1,\"partitions\":[" } END { print "]}" }' > delete-offsets.json
   kafka-delete-records.sh --bootstrap-server <bootstrap> --offset-json-file delete-offsets.json
   ```

   On a secured cluster add `--command-config <client.properties>` to both.
4. Resume the sink, then the sources (`spec.state: running`; in compose `curl -X PUT $CONNECT/connectors/<name>/resume`).
   The sink's committed offsets are the new start of each partition, so it goes on where it was, and the sources stream
   what waited in the WAL.

After the event (and the 7 days, or the erasure), check: `SELECT count(*) FROM raw.<context>_<table> WHERE tenant_id = '<slug>'`
is 0 for every table. With tenancy the raw tables force row-level security and only `app_analytics` and
`sink_analytics` have policies, so the migrator always counts 0 and proves nothing: run the check as `app_analytics`
in a transaction that first runs `SET LOCAL app.tenant = '<slug>'`. Without tenancy there is no row-level security and
the migrator is fine.

### Remove a service from analytics

1. Stop writes to the allowlist: raise the source service's allowlist to a version with no tables (or remove the file), and
   set `ANALYTICS_ENABLED=false` in the service's next deploy. The migrate step does not drop what it created.
2. The connectors: delete `analytics-source-<service>` (and every `-<alias>` one) and `analytics-sink-<service>`
   (`curl -X DELETE $CONNECT/connectors/<name>`; on Kubernetes delete the `KafkaConnector` resources).
3. The slots, then the publication, on the source database: `SELECT pg_drop_replication_slot('analytics_<service>');` (and the
   `_<alias>` slots), `DROP PUBLICATION analytics_<service>;`. A slot that stays retains WAL for ever.
4. The login: `REASSIGN OWNED BY cdc_<service> TO <owner>; DROP OWNED BY cdc_<service>; DROP ROLE cdc_<service>;` and remove
   its `pg_hba.conf` line and the Secret `analytics-cdc-<service>`.
5. The topics `cdc.<context>.*`, `cdc.signal.<service>`, `cdc.heartbeat.<service>`: delete the manifests (Strimzi deletes the
   topics).
6. The analytics side: remove the source from `sources.yaml` and its allowlist copy, then, as the migrator, drop its raw tables
   (`DROP TABLE raw.<context>_<table>, ...`) and the report columns or tables that were built from them in a following
   release. The reports keep their last figures until then.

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

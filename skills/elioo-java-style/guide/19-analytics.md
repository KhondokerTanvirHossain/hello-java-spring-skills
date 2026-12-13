## 19. Analytics

Business teams want figures across the whole system, a little behind real time, without each service
writing reporting code and without reports slowing the services. Each service database already holds
the data and Postgres can stream its changes: Debezium reads them for the tables and columns a service
allowlists, Kafka carries them, a sink upserts them into one separate Postgres, `analytics`, and an
analytics service refreshes report tables from there and serves them. (accepted: P52)

The pieces are opt-in. A service that publishes to analytics copies `kit/common/analytics/` and
`kit/<stack>/analytics/`, and keeps an allowlist; the analytics service is a service of its own, written
per system from `templates/{common,<stack>}/analytics/`, and the platform side is `platform/analytics/`
(`README.md`, `GO-LIVE.md`) with Kafka Connect in `platform/kafka/` (§16). `kit/README.md` and
`templates/README.md` list the files; `scripts/build-sample.sh --analytics` and `--analytics-service`
render and prove them. Rulings R1–R19 are in `decisions.md` P52.

### When to use it

- **Use it** for figures that span services (appointments per doctor per day, revenue by month),
  where a few minutes' delay is fine: the aim is a booking in the report within 150 seconds.
- **Do not use it** as a service's own read path: a screen that needs the owner's latest state calls
  the owner (REST, §16), and a copy another service reads is a P50 event or P45 read model, built for
  that service. `raw` is a copy of someone else's rows, never a source of truth.
- It adds a Connect cluster with one image, a second Postgres, a login, a publication and a slot per
  service database, and WAL retained while a slot lags.

### The allowlist

Each publishing service keeps `src/main/resources/analytics/allowlist.yaml`, a contract:

```yaml
version: 1
tables:
  appointment:
    columns: [id, doctor_id, patient_id, starts_at, status, created_at, updated_at, deleted_at]
    hash: [patient_id]
  doctor:
    columns: [id, specialty, created_at, updated_at, deleted_at]
    reason-identifying: {}
```

- **Default is nothing.** A table or column not listed never leaves the service. Each listed table and
  column exists in the service's changelogs, and the table has a primary key, which is listed (R1). The outbox, idempotency,
  `ref`, `platform` and the kit's other infrastructure tables are refused (R9).
- **Identifying columns.** `kit/common/analytics/identifying-columns.txt` lists names that identify a
  person (`full_name`, `given_name`, `family_name`, `surname`, `name`, `username`, `email`, `phone`, `mobile`,
  `address`, `notes`, `date_of_birth`, ids of people such as `created_by`, any `*_by` and `patient_id`, and more;
  `*` globs). Such a column leaves only **hashed**, or in clear with a
  written entry under `reason-identifying`. A blank reason is refused. A new name on the list is a
  change to the kit, not to a service.
- **Hashing.** Each column under `hash` is replaced in the source connector, before Kafka, by
  `HMAC-SHA256(key, utf8(value))` as lowercase hex (`HmacHash`; Debezium's `column.mask.hash` is not
  used: it is salted and character columns only). The same id hashes the same way, so joins still
  work. The key is per system, and with tenancy per tenant: `HMAC-SHA256(systemKey, utf8(tenantId))`,
  so one person cannot be linked across tenants. The system key is base64 of at least 32 bytes, from a
  secret through Connect's config provider, never in a rendered config.
- **The lock and the version** (R9). `allowlist.lock` beside it records, per version, the published and
  hashed columns, and each published column's type; `./gradlew analyticsAllowlistLock` writes it.
  Removing, renaming or un-hashing a column in the allowlist at the same version fails the build; the
  version goes up in the same change, and the analytics service then has to accept it (below). Adding
  a column only asks for a new lock, and the same release may add it to a tenant changeset: with
  tenancy the migrate publishes it once that schema's changelog has run.
  **Dropping or retyping a published column takes two releases.** Postgres refuses to drop or retype
  a column a publication lists, and the migrate step runs after the changelogs, so the column cannot
  leave the allowlist in the same change. Release 1 removes the column from the allowlist, raises the
  version and rewrites the lock; once it is deployed, release 2 drops or retypes it in the changelog.
  `AnalyticsAllowlistTest` refuses a changelog that drops, renames or retypes a column the committed
  lock still publishes, and `analyticsAllowlistLock` refuses to rewrite the lock while the changelog
  does. The guard trusts that the committed lock is what was deployed: a change that rewrites the
  lock and drops the column in one commit defeats it, and review has to catch that.
- **The published file.** The allowlist ships in the jar. The analytics service keeps a copy per
  source with its version (`platform/analytics/pull-allowlist.sh`), so the contract is the file and
  its version.
- `AnalyticsAllowlistTest` reads the changelogs statically, a unit test with no Docker, for the
  formatted-SQL subset §10 allows (R10).

### The source database

- **Postgres 17 or later with `wal_level=logical`** on every service database (R17: the kit's compose
  files set it, so joining analytics needs no restart). On Kubernetes, CloudNativePG with
  `max_slot_wal_keep_size=8GB`, `sync_replication_slots` and `hot_standby_feedback`
  (`platform/analytics/k8s/source-database-settings.yaml`); `1GB` in compose. A managed database needs its
  logical-replication parameter. On CloudNativePG and on a managed database, render the source connector
  with `CDC_SLOT_FAILOVER=true`: `sync_replication_slots` syncs only a slot created with `slot.failover=true`. Without failover slots, a failover loses
  the slot and the connector re-snapshots.
- **The publication** `analytics_<service>` lists exactly the allowlisted tables, **with column lists**
  (Postgres 15+): an unlisted column never leaves the database. **Replica identity stays `DEFAULT`**,
  the primary key (R1): `FULL` would force every column into the list. The `KeepStoredValues` SMT turns
  a hard delete into key plus `__deleted`, so the sink's upsert leaves the stored values in place.
- **The CDC login** `cdc_<service>` has `REPLICATION`, column-level `SELECT` on exactly the allowlisted
  columns (R4), `CONNECT` on its own database, and may write only `platform.cdc_heartbeat`. The migrator
  creates it, the publication and the grants, and sets its password through the driver's
  `alterUserPassword` (hashed with SCRAM-SHA-256 before it is sent, so no log holds the cleartext);
  Debezium creates the slot on first start. The migrator needs `CREATE` on the database, `CREATEROLE`,
  `REPLICATION` and `CONNECT` with the grant option: the DBA runs `db/analytics/bootstrap-analytics.sql`
  after §18's bootstrap (R-3b), or, without tenancy, once the migrator login exists.
  **The login is not least-privilege, and the docs do not say it is.** `REPLICATION` is cluster-wide: it
  lets the login create a slot with a logical-decoding plugin such as `test_decoding` and read every
  column of every table of any database it can connect to, so the column-level `SELECT` limits only the
  snapshot and the publication's column list only `pgoutput`. `CONNECT` is on `PUBLIC` by default.
  The DBA closes the rest once per cluster (`platform/analytics/GO-LIVE.md`): `REVOKE CONNECT ON DATABASE
  ... FROM PUBLIC` on every database with a `CONNECT` grant per login, and in `pg_hba.conf` no replication
  entry for `cdc_*` except from the Connect hosts, and none for `migrator_*`. The script's header has the
  stricter option, where the DBA creates the login and the publication.
- **The heartbeat.** `platform.cdc_heartbeat(id, beat_at, tenant_id)` (`kit/common/analytics/.../create-cdc-heartbeat-table.sql`,
  §10) holds one row per database alias, `main` by default. Debezium updates it every 30 s, so the slot
  advances on a quiet database, and it flows to `raw` as the lag gauge's source (R7). The gauge (`RawLagGauge`) polls on its own `fixedRate`
  schedule, so a long refresh never delays it.
- **The migrate step.** `CdcMigrationStep` (a `MigrationStep`, §10, §18) runs in the migrate run mode and
  applies the allowlist: login, grants, publication, heartbeat row. It is safe to run again and
  serialises publication changes with an advisory lock, because tenant schemas migrate in parallel.
  Nobody edits the publication by hand.
- **Settings.** `ANALYTICS_ENABLED` (`elioo.analytics.enabled`, default `false`: no publication, no
  login) and `ANALYTICS_CDC_PASSWORD` (never blank when enabled; from the secret store, never a file),
  with `ANALYTICS_DATABASE_ALIAS` and `ANALYTICS_REPLICATION_GRANT` (`attribute`, or the role a
  managed database grants, such as `rds_replication`).

### The pipeline

`platform/kafka/` runs Connect (§16): one image (`platform/kafka/connect/Dockerfile`: Debezium
`3.7.1.Final` plugins plus the platform's SMT jar) for compose and Strimzi (R15). Per service:

- **The source connector** `analytics-source-<service>`: `pgoutput`, publication and slot
  `analytics_<service>`, `publication.autocreate.mode=disabled`, `snapshot.mode=when_needed` (R2, so a
  lost slot snapshots again), `table.include.list` and `column.include.list` from the allowlist plus the
  heartbeat, a heartbeat every 30 s on `cdc.heartbeat.<service>` (`topic.heartbeat.prefix`), and
  incremental snapshots through the Kafka signal channel `cdc.signal.<service>` with `read.only=true`,
  no signal table (R3).
- **The SMT chain**, each step on data topics only: `unwrap` (`ExtractNewRecordState`: `__op`,
  `__source_ts_ms`, `__deleted`), `tenant` (with tenancy), `keep` (`KeepStoredValues`), `hash`
  (`HmacHash`), `route` (`ByLogicalTableRouter`: to `cdc.<context>.<table>`).
- **Topics** `cdc.<context>.<table>` (delete, 7 days, 6 partitions), `cdc.signal.<service>`,
  `cdc.heartbeat.<service>`, and Connect's own `connect.configs`, `connect.offsets`, `connect.status`
  (compacted), all declared in the system's `strimzi/topics/`, never created by Connect or a service.
- **The sink connector** `analytics-sink-<service>`: the Debezium JDBC sink, `insert.mode=upsert`,
  `primary.key.mode=record_key`, `delete.enabled=false`, `schema.evolution=basic`, into
  `raw.<context>_<table>` as `sink_analytics`, a member of `raw_owner`: it can add a column, never create
  a table. A hard delete reaches `raw` as `__deleted = true` with the stored values kept.
- **`render-connector.sh <allowlist> <service> <context> [--tenancy] [--database <alias>] [--format
  json|strimzi] [--out <dir>]`** writes both configs (R16), the sink only for the alias `main`; connection
  values come from the environment. Nobody writes a connector config by hand, and the rendered files sit beside the analytics
  service, where `check-skill.sh` compares them with a fresh render.

### With tenancy

A service with tenancy (§18) publishes the same way:

- The include regexes match every tenant schema: `t_[a-z0-9_]+\.appointment`. A regex alone would
  not publish a new tenant's tables: `CdcMigrationStep` adds them with `ALTER PUBLICATION … ADD TABLE` as
  each tenant migrates, in `watch` mode too (§18).
- **`TenantId`** sets `tenant_id` on key and value from the topic's schema (`t_north_east` becomes
  `north-east`), before the router merges the topics (R6). Hash keys are per tenant (above).
- `platform.cdc_heartbeat` has row-level security, plus a policy for `cdc_<service>`.
- **A tenant with a database of its own** (§18, moving a tenant) gets its own source connector
  `analytics-source-<service>-<alias>` and slot `analytics_<service>_<alias>`, because slot names are
  cluster-wide (R8); the publication keeps its name, and its heartbeat row is the alias. It keeps the
  service's `topic.prefix`, so a signal on `cdc.signal.<service>` reaches every source of the service; it
  gets `custom.metric.tags=database=<alias>` (its own JMX beans and metric series) and its own signal group
  `cdc-signal-<service>-<alias>`.
- The topics are shared: every tenant of the context, own-database ones included, writes to the same
  `cdc.<context>.<table>`, its records spread over every partition. Kafka cannot delete one tenant's
  records from them.
- Adding a tenant needs no connector change. Removing one needs the tenant's writes stopped (its
  own-database source deleted) and the sink drained past them before the registry emits `removed` (below).

### The analytics service

A service kind, written per system from `templates/{common,<stack>}/analytics/`: reports are business
specific. It is a normal hexagonal service (§4–§6), with a report as its use case.

- **`analytics.properties`** (the template's) goes **last** on the one `spring.config.import` line of
  `application.properties`: `spring.config.import=classpath:messaging.properties,classpath:tenancy.properties,classpath:analytics.properties`
  with tenancy, `classpath:analytics.properties` alone without. A later import outranks an earlier one,
  and this file overrides two of theirs: it switches the outbox relay off (`elioo.messaging.relay.enabled`;
  the service publishes nothing and its login has no grant on the outbox table) and splits the routes
  (`elioo.tenancy.tenant-routes` the viewer's, `elioo.tenancy.platform-routes` the admin's). Put it
  before `tenancy.properties` and `/analytics-admin/**` becomes a tenant route under `/api/**`; before
  `messaging.properties`, and the relay starts and fails every round.
- **`analytics/sources.yaml`** names each source's `context` (the raw prefix), the allowlist versions it
  `accepts`, its `copy` and, when the build can reach it, the source's `published` file. `reports`
  list the columns each reads and whether it is `sensitive`. `SourcesTest` fails the build when a copy
  is at a version not accepted, a copy is behind the published file, a report reads a column the copy
  lacks, or reads an identifying column without `sensitive`.
- **`raw` and `report`** are schemas of the `analytics` database, built by the service's own
  changelog: `raw.<context>_<table>` one per copied table plus the heartbeat, each with `__ingested_at`
  (set by the trigger `raw.touch_ingested_at()`) and `__deleted`. Each raw column holds what its source
  column holds (the type in the source's `allowlist.lock`, a `character varying` at least as long; a hashed
  column `character(64)`): a value the raw column refuses stops the sink task, and every table it writes. `report` tables are **ordinary tables
  kept by a job**, not materialized views: Postgres cannot apply row-level security to a view.
- **The roles** (R11, `platform/analytics/compose/init-analytics.sql`): `migrator_analytics` owns the
  database (a migrate deploy works only on a database its migrator owns), `raw`, `report` and the report
  tables; `raw_owner` (NOLOGIN) owns the raw tables; `sink_analytics` is its member; `app_analytics`
  owns nothing and holds `SELECT`/`DELETE` on raw, `SELECT`/`INSERT`/`UPDATE`/`DELETE` on report.
  Changesets run in the Liquibase contexts `single` (default) and `tenancy`, chosen by `ANALYTICS_MODE`
  before the first deploy: with tenancy, every raw and report table has `tenant_id NOT NULL`. Switching an
  existing single-tenant analytics database to tenancy needs a rebuild of `raw` and `report`. The service
  gets `ELIOO_TENANCY_ENABLED=true` exactly when `ANALYTICS_MODE=tenancy`: `AnalyticsModeCheck` refuses to
  start when they disagree (tenancy off over forced row-level security would serve every report empty, with
  a 200), from the settings alone, so a start-up with the database down is unchanged; a migrate run, which has
  no tenancy layer, takes `ANALYTICS_MODE` only. `tenancy` also needs the tenancy layer (`core/tenancy`), the
  code that sets the tenant before a query; in a service built without it, `single` starts with the switch on,
  which then only names the caller's tenant.
- **The refresh** (R12) runs every `elioo.analytics.refresh-interval` (`PT1M`) at READ COMMITTED: it
  re-reads the rows ingested since the watermark minus two minutes, so a late row is counted; a
  `<report>_src` table remembers where each source row was counted, so a reschedule moves the count;
  `pg_try_advisory_xact_lock` keeps two replicas from running it; days are UTC; a run past
  `elioo.analytics.refresh-timeout-seconds` is cancelled and rolled back, so the last good report stays.
  It is timed and counted (`elioo.analytics.report.refresh.duration`, `.failures`).
- **Two limits.** The two-minute slack assumes a sink transaction commits within two minutes of the
  `__ingested_at` it stamps (a row that commits later than that with an older stamp is missed until the
  next rebuild); a long-running sink transaction or a very slow sink needs a larger slack. And a publishing
  source with `isolation=rls` (tenant rows in shared tables, not schemas) is not supported and not built: the
  `TenantId` SMT reads the tenant from the schema of the topic.
- **The routes** (R13), with §6's role segment: `GET /api/v1/analytics/analytics-viewer/<report>?from&to&…`
  for a client's business team and `…/analytics-admin/<report>` for the operator's. Without tenancy a
  viewer sees the whole system, because the client owns the whole deployment. With tenancy the viewer's
  is a tenant route; the admin's is a platform route, which reads every tenant and takes `tenantId` to
  narrow. A platform route binds no tenant, so an admin whose token carries one (a tenant realm's own
  user holding `analytics-admin`) is refused with `AUTH_FORBIDDEN` and a WARN; only a platform-realm admin reads all.
- **Row-level security with tenancy** (R11, R18): `FORCE ROW LEVEL SECURITY` on every raw and report
  table, the policy `current_setting('app.tenant', true) IN (tenant_id, '*')`, the sink's own
  `USING (true)`, and a service login that owns none of the tables, so no owner bypass exists. The
  service uses §18's tenancy layer for **identity only** (`isolation=rls`): no placements, no tenant
  transactions, its own `SET LOCAL app.tenant`. `*` is set only by kit code, for the admin route, the
  refresh and the lag gauge, and a slug can never be `*`. A viewer of tenant A gets no row of tenant B
  from any report.
- **Tenant removal** (R19). On `removed` from `platform.tenant.v1` the service deletes that tenant's
  rows under `SET LOCAL app.tenant = '<slug>'`, so the policy itself bounds the delete; it needs
  `MESSAGING_ENABLED=true`, and its outbox relay stays off (it publishes nothing). Offboarding must stop
  the tenant's writes and drain the sink first: a late change would write raw rows again, and the
  compacted topic does not fire `removed` twice. The tenant's records then age out of the shared `cdc.*`
  topics in their 7 days.
- **What a report returns:** aggregates, or rows keyed by hashed ids. A report that reads an identifying
  column is `sensitive`, needs that column's `reason-identifying` at the source, and audits each read
  (§17, P46).
- **The analytics database down** answers 503 `DOWNSTREAM_UNAVAILABLE` (R14), as a dependency would;
  any other database failure stays 500 `DATABASE_ERROR` (§8). Down is no connection, or a driver error
  whose SQLSTATE says the server or connection is gone (none, class 08, 53, or 57P), on both stacks. A report refresh that fails keeps the last
  good table and counts a failure.
- **Reactive:** the refresh job waits for its run with `block(Duration)` in `adapter/in/schedule/*Job.java`,
  the one `block(Duration)` the kit's Checkstyle allows outside a messaging listener (§5). **Servlet:** it calls the use case directly.

### Deploy order

A change always goes in this order (spec A§6a), a table at a time:

1. The source service's migrator updates the publication and the grants.
2. The analytics migrator updates `raw`.
3. The pipeline applies the connector update (`render-connector.sh`).
4. For a new table or column, an incremental snapshot of that table through `cdc.signal.<service>`.

`schema.evolution=basic` makes a wrong order harmless for the column itself: it arrives late at worst.
A value written to a new column before step 3 is restored by step 4 (R-M1). The analytics service's
repository holds the connector configs, the `raw` DDL and `sources.yaml`.

### Operations

- **Metrics and alerts** (`platform/analytics/k8s/prometheus-rules.yaml`): `AnalyticsConnectorNotRunning`
  (a connector or task not `running` for 5 minutes), `AnalyticsSlotWalRetained` (retained WAL over 2 GB;
  matches the postgres_exporter and the CloudNativePG metric names, R-M2), `AnalyticsSinkLag`,
  `AnalyticsRawStale` (`elioo.analytics.raw.lag` over 120 s, from the heartbeat) and
  `AnalyticsReportRefreshFailing`.
- **Runbook**, `platform/analytics/GO-LIVE.md`: restart a failed connector, re-snapshot a table, drop and
  re-create a slot, rebuild `raw` (truncate first, so rows deleted during a gap do not survive), add a
  table or a column. A stopped connector loses nothing: its changes wait in the slot's WAL, until
  `max_slot_wal_keep_size` invalidates the slot. The rebuild also resets the reports: as the migrator,
  `TRUNCATE report.<report>, report.<report>_src, report.refresh_state` (`TRUNCATE`, because with tenancy
  `DELETE` by the owner deletes nothing under forced row-level security), and the next refresh builds them from
  the raw rows. The runbook also covers removing a tenant (its records stay in the shared topics for their
  7 days; erasing them at once truncates every tenant's records the sink has already written, never to the end offset),
  removing a service from analytics, and spotting an unplanned snapshot.
- **The checklist** in `GO-LIVE.md` follows `platform/kafka/GO-LIVE.md`: the analytics database and its
  roles, the Kafka secrets (`analytics-hmac`, `analytics-sink`, `analytics-cdc-<service>`; keep the HMAC
  key recoverable: losing it makes every hash unreproducible), the source databases' settings, the
  migrators, the topics, the connectors and the alerts.

### Tests

- **Kit (copied, run in the service's build):** per stack `MigrateAnalyticsIntegrationTest` (the migrate step
  as a deploy), `AnalyticsAllowlistTest` (the allowlist against the
  changelogs, the lock and the identifying list, with `AllowlistTest`, `ChangelogSchemaTest`),
  `CdcPublicationIntegrationTest` and `CdcMigrationStepIntegrationTest` (publication equals allowlist,
  grants, heartbeat, a second run, concurrent runs), and with schema-isolated tenancy
  `MigrateAnalyticsTenancyIntegrationTest`.
- **Template (analytics service):** `SourcesTest`, `ReportRangeTest`, the services' unit tests,
  `AnalyticsSchemaIntegrationTest` (roles' limits, raw covers every copied column, forced row-level
  security, every changeset rolls back), `AnalyticsMigrateDeployIntegrationTest`, the refresh tests
  (idempotent, late rows, reschedule, a failed run keeps the last table, concurrent runs), the route
  tests, `RawLagGaugeIntegrationTest`, `AnalyticsSchedulingIntegrationTest`; with tenancy `AnalyticsRowLevelSecurityIntegrationTest` and
  `TenantRemovedIntegrationTest`.
- **The pipeline** (`bash platform/analytics/tests/pipeline.sh [--tenancy]`, needs Docker): real Postgres,
  Kafka, Connect with Debezium and the SMTs, the sink and the analytics database. It proves that only
  allowlisted columns arrive, ids are hashed as an independent HMAC says, a hard delete keeps the stored
  values, the heartbeat flows, a new column becomes a nullable raw column, the sink cannot create a table,
  and an incremental snapshot runs through the Kafka signal. `render-test.sh` checks the renderer against
  golden files, and the SMTs have unit tests in `platform/analytics/smt/`.

### Rules

- **Enforced (kit)** Only allowlisted tables and columns leave a service; each exists in the changelogs, each table has a primary key and lists it, and infrastructure, ref and platform tables never are (`AnalyticsAllowlistTest`). (accepted: P52)
- **Enforced (kit)** An identifying column leaves only hashed or with a written `reason-identifying` (`identifyingColumnsNeedAReason`).
- **Enforced (kit)** Renaming, dropping or un-hashing an allowlisted column raises the allowlist version in the same change (`renamedOrDroppedColumnNeedsVersionBump`, `unhashingAColumnNeedsAVersionBump`).
- **Enforced (kit)** A changelog never drops, renames or retypes a column the committed lock still publishes: release 1 removes it from the allowlist and raises the version, release 2 drops or retypes it (`changelogDroppingAPublishedColumnNeedsTwoReleases`, `changelogRetypingAPublishedColumnNeedsTwoReleases`).
- **Enforced (kit)** The migrator keeps the publication `analytics_<service>` equal to the allowlist, with column lists; nobody edits it by hand.
- **Convention** Connector configs come only from `render-connector.sh`; no key or password in a rendered config.
- **Enforced** The analytics service accepts each source version it reads and its raw tables cover every copied column, each with a type that holds the source's (`SourcesTest`, `rawCoversEveryCopiedColumn`, `rawTypesHoldTheSourceTypes`).
- **Enforced** [tenancy] Every raw and report table has forced row-level security and the service's login owns none (`everyTableHasForcedRowLevelSecurity`, `appLoginOwnsNothing`).
- **Enforced** The analytics service starts only when `ANALYTICS_MODE` and `ELIOO_TENANCY_ENABLED` agree, both `tenancy`/`true` (with the tenancy layer) or both `single`/`false`; without the tenancy layer, `single` with the switch on starts and `tenancy` never does (`AnalyticsModeCheck`, `AnalyticsModeCheckTest`).
- **Convention** Reports return aggregates or hashed ids; a report reading an identifying column is `sensitive` and audits each read (P46).
- **Convention** The analytics service's `analytics.properties` is last on the one `spring.config.import` line, after `messaging.properties` and `tenancy.properties`, so its relay switch and route split win. (accepted: P52)

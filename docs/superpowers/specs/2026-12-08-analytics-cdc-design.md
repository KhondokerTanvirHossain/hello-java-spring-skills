# Analytics through change data capture (P52) — design

Status: approved by Tanvir, 2026-12-08
Part of: the second platform round (tenancy P51 → analytics P52; several databases per context is
parked for later).
Depends on: messaging P50 (Kafka, Strimzi, topic conventions), gateway P49, auth P48, tenancy P51
(optional layer), guide §9/§10 (persistence, Liquibase).

## 1. Intent

Business teams need figures across the whole system: Tanvir's own business team, and his clients'
business teams, who get their analytics from him. Today Tanvir builds custom dashboards. They need
an API behind them that answers across every service's data, a little behind real time, without
each service writing reporting code and without reports slowing the services.

What success looks like:
- a service adds a table to its analytics allowlist;
- within a minute of a change in that table, the row is in the analytics database;
- a report endpoint of the analytics service returns the new figure through the gateway;
- Tanvir's dashboard shows it;
- a client's business team sees the same dashboard with only its own figures;
- no identifying patient column ever reaches the analytics database unless a service declared it
  with a reason.

## 2. Goals, non-goals, anti-goals

Goals
- Debezium reads each service's allowlisted tables and columns through Postgres logical replication
  into Kafka.
- A sink keeps a copy in a separate analytics Postgres.
- An analytics service, written per system with the skill's templates, serves report endpoints
  through the gateway.
- It works for a system without tenancy. With tenancy on (P51), the same pipeline carries the
  tenant, and a client sees only its tenant.
- Both stacks for the analytics service.

Non-goals
- Dashboards themselves. Tanvir builds them as his own front end. Metabase or a similar tool can be
  pointed at the analytics database later for ad-hoc work; it is not part of this build.
- ClickHouse or a cloud warehouse. Postgres is chosen; moving later means a new sink, not a new
  pipeline.
- History of every change. The analytics copy is the latest state per row. The audit trail (P46)
  is the record of changes.
- Analytics on audit or activity records.
- A central view across separate deployments. It is a later addition, where each deployment would
  forward anonymised aggregates.

Anti-goals
- A service's internal column change silently breaking a report.
- An identifying patient column in the analytics database that no service declared.
- One client seeing another client's figures.
- A stalled connector filling a service database's disk with retained WAL unnoticed.

## 3. Decided with Tanvir (2026-12-08)

| Question | Decision |
|---|---|
| Who reads analytics | Tanvir's business team, and his clients' business teams |
| Tenancy | optional: the design works without it and adds a layer when it is on |
| What Debezium reads | the tables themselves, limited to an allowlist per service |
| Where data lands | a separate Postgres analytics database |
| How it is consumed | an analytics service with report endpoints; Tanvir's custom dashboards call them; Metabase not now |
| Deployment unit | one analytics setup per deployment; a central view across deployments is a later addition, not this build |

## 4. Approaches considered

**Source.**
- **Tables with an allowlist: chosen.** No service code. Any table can be added. Full change stream.
  The coupling to internal columns is contained by the allowlist and a build check (§5.2).
- *The outbox events only (P50).* A stable contract, but analytics sees only what services chose to
  publish, so a new report often means a service change.

**Store.**
- **Separate Postgres: chosen.** Known to the team, fine up to tens of millions of rows, with SQL
  reports.
- *ClickHouse.* Faster at scale, but a new engine to operate.
- *A cloud warehouse.* Patient-related data leaves the infrastructure.

**Consumption.**
- **An analytics service with report endpoints: chosen.** It fits Tanvir's custom dashboards, gives
  one access model with Keycloak, and serves API and MCP clients too.
- *A BI tool for everyone.* A second login and permission system.

## 5. The design

### 5.1 The source side: Postgres logical replication

- **Postgres 17 or later.** Tenancy already needs 16; 17 adds failover slots.
- Each service database runs with `wal_level=logical`. The guide's database settings and the
  compose and Kubernetes manifests set it.
- **Hosting, either way.**
  - In-cluster, the guide names CloudNativePG, whose logical-slot synchronisation keeps the slot
    through a failover.
  - Managed databases (RDS and the like) need their logical-replication parameter and the
    connector's `failover` slot option.
  - Without failover slots, a failover loses the slot, and the connector re-snapshots (below).
- Per service:
  - a publication `analytics_<service>` lists exactly the allowlisted tables;
  - a replication slot `analytics_<service>` belongs to that service's Debezium connector;
  - a login `cdc_<service>` has `REPLICATION` and `SELECT` on the allowlisted tables only.
  The service's `migrate` run mode creates and updates all three from the allowlist (§5.2), so
  the publication always matches the allowlist.
- **The publication lists columns.** A publication with column lists (Postgres 15+) carries only
  the allowlisted columns, so an unlisted column never leaves the database at all, not just the
  connector.
- **The row's values survive a delete.** Postgres refuses `REPLICA IDENTITY FULL` on a table
  whose publication has a column list, so the identity stays the primary key, which the allowlist
  must list. A small SMT (`KeepStoredValues`, in `platform/analytics`) turns a delete into an
  update of the key and `__deleted` only, and drops Debezium's placeholder for unchanged large
  (TOAST) columns. The sink then updates only those fields, so the soft delete in `raw` keeps the
  stored values. (Changed during planning, 2026-12-08; the result is what was approved.)
- **With tenancy.** A new tenant's tables are added to the publication by the service's migrator
  when it migrates that tenant (P51 watch mode), with `ALTER PUBLICATION … ADD TABLE`. A regex in
  the connector alone would not publish them.
- **WAL safety.**
  - Debezium writes a heartbeat every 30 s with `heartbeat.action.query`, an update to
    `platform.cdc_heartbeat`. That table is in the publication and is the only table
    `cdc_<service>` may write. This keeps the slot advancing even when this database is quiet but
    others on the cluster are writing.
  - An alert fires when a slot's retained WAL passes a threshold, 2 GB by default.
  - The runbook says how to drop a stuck slot and re-snapshot.
  - `max_slot_wal_keep_size` caps the worst case: Postgres invalidates the slot rather than
    filling the disk.
  - The connector runs with `snapshot.mode=when_needed`, so a lost slot leads to a fresh snapshot
    instead of a failed connector.
  - The recovery runbook truncates the affected `raw` tables first, so rows deleted during the gap
    don't survive the re-snapshot.
- The outbox, idempotency and other infrastructure tables are never in a publication. Analytics
  reads business tables only.

### 5.2 The allowlist, a contract

- Each service keeps `src/main/resources/analytics/allowlist.yaml`:
  ```yaml
  version: 1
  tables:
    appointment:
      columns: [id, doctor_id, patient_id, starts_at, status, created_at, updated_at, deleted_at]
      hash: [patient_id]          # pseudonymised with a keyed hash, never the raw value
    doctor:
      columns: [id, specialty, created_at, deleted_at]
      reason-identifying: {}       # an identifying column must be listed here with a reason
  ```
- **Default is nothing.** A table or column not listed never leaves the service.
- **Identifying columns.** Names, contact details, free-text notes and the like are forbidden unless
  listed under `reason-identifying` with a written reason. A build check refuses known identifying
  column names (a list in the kit: `full_name`, `email`, `phone`, `mobile`, `address`, `notes`,
  `date_of_birth`, …) outside that list.
- **Hashed columns.**
  - A small SMT in `platform/analytics` replaces each listed value with HMAC-SHA256 under a secret
    key. Debezium's own `column.mask.hash` is not used: it works only on character columns, and it
    is a salted digest, not a keyed hash.
  - The same id always hashes the same way, so joins still work across tables and services, and
    the raw id never leaves.
  - **The key is per system**, and with tenancy **per tenant**, derived as HMAC of the system key
    and the tenant id. The same person can't be linked across tenants, and one tenant's key
    reveals nothing about another's.
  - The key comes from a secret through Connect's config provider: the Kubernetes secret provider
    on Strimzi, a file provider in compose. It never sits in a rendered config.
- **The build check, a kit test `AnalyticsAllowlistTest`.**
  - Every allowlisted table and column must exist in the service's Liquibase changelogs.
  - Renaming or dropping an allowlisted column fails the build unless the allowlist `version` goes
    up in the same change.
  - The analytics service declares which source versions its reports accept (§5.5). Its own build
    fails if a version it reads is gone, so the break is caught before deploy, not in production.
- A generator script, `platform/analytics/render-connector.sh`, turns the allowlist into the
  Debezium connector config: `table.include.list`, `column.include.list` and the masks. Nobody
  writes connector configs by hand.

### 5.3 Kafka Connect and Debezium

- **Kafka Connect** runs in the platform's Kafka:
  - on Kubernetes, a Strimzi `KafkaConnect` with the Debezium Postgres and JDBC sink plugins, and
    one `KafkaConnector` per service;
  - in compose, a Connect container.
  It lives in `platform/kafka/`, next to the existing manifests.
- **One source connector per service database** with `plugin.name=pgoutput`, the publication and
  slot from §5.1, and `snapshot.mode=initial`.
  - The first start copies the allowlisted tables, then it streams.
  - Adding a table later runs an incremental snapshot through Debezium's **Kafka signal channel**
    (topic `cdc.signal.<service>`). There is no signal table, so nothing is needed per tenant
    schema.
- **Topics.**
  - `cdc.<context>.<table>`, routed by an SMT.
  - Values unwrapped to the row's new state (`ExtractNewRecordState`), with fields `__op`,
    `__source_ts_ms` and `__deleted`.
  - JSON **with embedded schemas** (`schemas.enable=true`), because the JDBC sink needs typed
    records. This is verbose, but it needs no schema registry. `decimal.handling.mode=string`.
  - Retention 7 days. The analytics database holds the state, and a rebuild re-snapshots.
  - Created by the topic manifests, like P50 topics.
- **With tenancy (P51).**
  - The connector's include list matches every tenant schema (`t_.*\.<table>`).
  - `ByLogicalTableRouter` merges each table's tenant topics into one `cdc.<context>.<table>`
    topic.
  - `tenant_id` goes on the key through the router's key field, and on the value through
    `ExtractNewRecordState` `add.fields=source.schema`, mapped from `t_<tenant>`. Hundreds of
    tenants never become hundreds of topics.
  - Tenants on different migration versions can send different column sets into one topic. That
    is safe because migrations only add (P51), and the sink adds nullable columns (§5.4).
  - Placements on a tenant's own database get their own connector, which writes to the same
    topics.

### 5.4 The sink: the analytics Postgres

- A separate Postgres, `analytics`, owned by the analytics service. The analytics service's
  migrator owns its schemas:
  - `raw`, the copies;
  - `report`, built from `raw`.
- **A Debezium JDBC sink connector** (Apache-2.0) per source service writes into
  `raw.<context>_<table>` with `insert.mode=upsert` on the primary key (plus `tenant_id` with
  tenancy).
  - `schema.evolution=basic`, so a column added at the source becomes a nullable column in `raw`
    and the order of deploys can't break the sink.
  - Deletes become `__deleted = true`, a soft delete, so a report can count what existed on a date.
  - The analytics service's migrator creates the `raw` tables from the allowlist, with deliberate
    types and indexes. The sink only ever adds columns.
- **Freshness:**
  - `raw` is current within a minute, usually seconds. A metric shows the lag per table.
  - Reports refresh every minute by default, so a figure reaches a report endpoint within about
    two minutes.
  - A report that needs it fresher may read `raw` directly.

### 5.5 The analytics service

The analytics service is written per system with the skill. Reports are business-specific, so it is
not a finished platform service. The skill gives:
- a template service kind, `analytics`, on both stacks;
- report endpoints in the usual style: `GET /api/v1/analytics/<report>?from&to&…`, the envelope,
  paging and errors;
- the `report` schema, built from `raw` by SQL in the service's own changelog. Report tables are
  **ordinary tables kept by a scheduled job** (incremental, keyed by day and, with tenancy,
  tenant). They are not materialized views, because Postgres can't apply row-level security to a
  view, and a view's owner bypasses it.
- the accepted source versions, in `analytics/sources.yaml` (§5.2).

**Access.**
- Endpoints go through the gateway, with roles `analytics-viewer` (a client's business team) and
  `analytics-admin` (Tanvir's business team).
- **Without tenancy:** a viewer sees the whole system's figures, because the client owns the whole
  deployment.
- **With tenancy:**
  - every `raw` and `report` row has `tenant_id`;
  - a viewer's queries are filtered by the token's tenant, through `SET LOCAL app.tenant` and
    row-level security with `FORCE ROW LEVEL SECURITY` on every `raw` and `report` table;
  - the analytics service connects as a role that owns none of these tables, so no owner bypass is
    possible;
  - a test proves that a viewer of tenant A gets no row of tenant B from any report;
  - only `analytics-admin` on a platform route reads across tenants.
  - When a tenant is removed (P51 offboarding), the analytics service deletes that tenant's rows on
    the registry's event.

**What reports return.** Aggregates, or rows keyed by hashed ids. A report that returns an
identifying column needs that column's `reason-identifying` at the source and is marked sensitive,
so each read is audited (P46).

### 5.6 Operations

- Metrics and alerts:
  - connector state, which must be `RUNNING`;
  - replication-slot retained WAL;
  - sink lag per topic;
  - report refresh duration and failures.
- Runbook:
  - restart a failed connector;
  - re-snapshot a table;
  - drop and re-create a slot;
  - rebuild `raw` from a re-snapshot;
  - add a table, which means editing the allowlist, then a migrator run, then a connector update
    and an incremental snapshot.

### 5.7 Skill changes

- `platform/kafka/`: Kafka Connect (Strimzi `KafkaConnect` and compose) with Debezium plugins.
- `platform/analytics/`: `render-connector.sh`, the sink connector template, the analytics
  Postgres manifests and the runbook.
- Kit:
  - the allowlist convention;
  - `AnalyticsAllowlistTest` and the identifying-column list;
  - the migrator creating the publication, slot user and signal table;
  - `wal_level=logical` in the database settings.
- Templates: the `analytics` service kind and one example report.
- Guide: a new §19 Analytics. §9 and §10 updated for the publication and signal table. §16 updated
  for the Connect topics. `RULES.md` regenerated.
- `decisions.md`: P52 accepted with this spec.
- Demos:
  - both demos gain Kafka Connect, the analytics Postgres and an analytics service with an
    "appointments per doctor per day" report;
  - the smoke books an appointment and sees the figure in the report through the gateway;
  - a renamed allowlisted column fails the build (a violation fixture).
  - The tenancy layer is proven when P51 is built.

## 6. Failure modes

| Failure | What happens |
|---|---|
| Connector stopped | Changes wait in the slot's WAL; the alert fires; a restart resumes with no loss |
| A connector stopped too long | The slot is invalidated at `max_slot_wal_keep_size`; the database is safe; the runbook truncates the affected `raw` tables; `when_needed` re-snapshots |
| A database failover without failover slots | The slot is lost; same recovery as above |
| A service renames an allowlisted column | Its build fails unless the allowlist version goes up; then the analytics service's build fails until its report accepts the new version |
| The analytics database is down | The sink retries; Kafka holds 7 days; reports answer 503 |
| A report refresh fails | The last good report stays; the failure metric alerts |
| An identifying column is added to the allowlist without a reason | The build fails |

## 6a. Where things live and the deploy order

- **The analytics side owns the pipeline.** The analytics service's repository holds:
  - the connector configs, rendered by `render-connector.sh` from the source services' allowlists;
  - the `raw` DDL;
  - `sources.yaml`.
  A copy of each source allowlist is pulled in with its version by a script. Its build check fails
  when a copy is stale against the version the source service publishes.
- **Each source service publishes its allowlist** as a file in its build artifact. The contract is
  the file and its version.
- **Deploy order for a change:**
  1. the source service's migrator updates the publication;
  2. the analytics migrator updates `raw`;
  3. the analytics pipeline applies the connector update;
  4. for a new column, an incremental snapshot of that table (Kafka signal).
  `schema.evolution=basic` makes a wrong order harmless for the column itself: it is added late at
  worst. A value written to the new column before the connector update is restored by the step 4
  snapshot, not by streaming. (Wording corrected by ruling R-M1, 2026-12-09.)

## 7. Left to the builder

- The exact SMT chain and the sink connector settings.
- The refresh schedule per report.
- How each report table is refreshed incrementally (they are ordinary tables, §5.5).
- Alert thresholds beyond the defaults stated.
- The Kafka Connect image build (Strimzi build or a prebuilt image with pinned plugin versions).

## 8. My calls (for Tanvir to check)

1. **Logical replication with `pgoutput`**, a publication and slot per service, and a
   least-privilege `cdc_<service>` user, all created by the service's migrator from the allowlist.
2. **WAL safety:** heartbeat, a retained-WAL alert and `max_slot_wal_keep_size`. A stuck connector
   can never fill the service database's disk.
3. **The allowlist is a versioned contract.** Nothing leaves by default. Identifying columns need a
   written reason. Ids are hashed with a keyed hash (call 11). A build check guards renames and drops on both
   sides.
4. **Latest state only, with soft deletes**, in `raw`, and `report` built by SQL. History stays the
   audit trail's job.
5. **JSON with embedded schemas, no schema registry**, `cdc.<context>.<table>`, 7-day retention,
   the Debezium JDBC sink with `schema.evolution=basic`.
6. **With tenancy, tenant topics are merged per table** with `tenant_id` added from the schema
   name, and row-level security in the analytics database.
7. **The analytics service is a template service kind**, not a finished platform service, because
   reports are business-specific.
8. **Reports return aggregates or hashed ids.** A report showing an identifying column is a
   sensitive read and is audited.
9. **The outbox and infrastructure tables are never published to analytics.**
10. **Postgres 17+, publications with column lists, primary-key identity with a
    `KeepStoredValues` SMT** so a soft delete keeps the stored row, a heartbeat table, the Kafka signal channel, and `snapshot.mode=when_needed`. The
    runbook truncates before a re-snapshot.
11. **IDs are hashed with HMAC under a key per system, derived per tenant**, using a small SMT in
    the platform. Keys come from a config provider.
12. **Report tables are ordinary tables with forced row-level security**, not materialized views,
    and the analytics service's role owns none of them.
13. **The analytics service's repository owns the connectors and `raw`.** Allowlists travel as
    versioned files. The deploy order is fixed, and the sink's additive schema evolution makes a
    wrong order harmless.
14. **Freshness:** `raw` within a minute, reports within about two.

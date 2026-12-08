# Analytics through change data capture (P52) implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A service lists tables and columns in an allowlist. Within a minute of a change, the row
is in a separate analytics Postgres. An analytics service, written from the skill's new `analytics`
service kind on either stack, serves the figure through the gateway. With tenancy on (P51), each
client's viewers see only their own tenant's rows.

**Architecture:**
- **Source side (kit layer `kit/common/analytics/`).**
  - `allowlist.yaml` is the contract. `AnalyticsAllowlistTest` checks it against the service's
    Liquibase changelogs and against a checked-in `allowlist.lock`.
  - The `migrate` run mode from plan 1 calls `CdcPublication`. It keeps the publication
    `analytics_<service>` equal to the allowlist, with column lists. It also maintains the login
    `cdc_<service>` and `platform.cdc_heartbeat`. With tenancy it adds each new tenant schema's
    tables as that tenant is migrated.
- **Pipeline (`platform/kafka/` and `platform/analytics/`).**
  - One Kafka Connect image: the Strimzi Kafka base, the Debezium Postgres and JDBC sink plugins,
    and the platform's SMT jar (`HmacHash`, `TenantId`, `KeepStoredValues`).
  - Per source database, one Debezium source connector writes to `cdc.<context>.<table>`.
  - Per source service, one JDBC sink connector upserts into `raw.<context>_<table>` in the
    `analytics` database.
  - `render-connector.sh` renders both connectors from the allowlist. Nobody writes a connector
    config by hand.
- **Analytics service (templates `templates/{common,<stack>}/analytics/`).**
  - It owns `raw` and `report` through its own changelog.
  - A scheduled job keeps the report tables, refreshing them incrementally.
  - Report endpoints sit under the `analytics-viewer` and `analytics-admin` role segments.
  - With tenancy, row-level security on every table: `FORCE`, keyed by `app.tenant`. The
    service's login owns none of the tables.

**Tech Stack:**
- Java 25, Spring Boot 4.1.3 on both stacks, Gradle 9.9.2.
- Postgres 17 with logical replication (`pgoutput`) and publications with column lists.
- Kafka 4.2.2, Strimzi 1.3.1 (`KafkaConnect`, `KafkaConnector`).
- Debezium 3.7.1.Final (Postgres source, JDBC sink).
- `org.apache.kafka:connect-api` / `connect-transforms` 4.2.2 for the SMT jar.
- Testcontainers (the kit's catalog version) and `postgres:17-alpine`.
- Python 3 with PyYAML, for `render-connector.sh`.

**Spec:** `docs/superpowers/specs/2026-12-08-analytics-cdc-design.md` (approved; "A§" below) and the
shared names in `docs/superpowers/plans/2026-12-08-tenancy-analytics-contract.md` (the contract wins
over this plan). T§5.4 and T§5.7 of `docs/superpowers/specs/2026-12-08-multi-tenancy-design.md` shape
schemas and topics. Section numbers "§N" alone mean `skills/elioo-java-style/guide/NN-*.md`. `S` below is
`skills/elioo-java-style`.

**Runs after** plans 1–3 (`2026-12-08-tenancy-kit.md`, `2026-12-08-tenant-registry.md`,
`2026-12-08-gateway-tenancy.md`), on the same branch. This plan consumes their outputs by the
contract's names. Task 1 checks that they landed; it never builds or patches their code.

## Global Constraints

**Branch, disk, hygiene**
- Branch `feat/tenancy-analytics`, worktree `../hjss-worktrees/tenancy-analytics`. Every task ends
  in one commit whose message ends with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.
  No push.
- **Disk:** a controller stops dispatching when free disk drops under 5 GB
  (`df -Pk . | awk 'NR==2{print $4}'` < 5242880). Every script that builds an image or starts a
  compose stack refuses to start under 5 GB, as `tests/messaging/demo-smoke.sh` does. The Connect
  image is about 900 MB.
- Never write an employer, company, client or office product name into any file. Never open
  anything under `tests/behaviour/`.
- All fixed skill decisions hold: §4/§5 layering, §6 role segments (P20), §7 logging (D17), §8
  errors, §9 pool rule (P36), P38, §10 changelog rules, §16 topics declared in manifests.

**Versions (checked 2026-12-08)**
- Debezium `3.7.1.Final`. `io.debezium:debezium-connector-postgres` and
  `io.debezium:debezium-connector-jdbc` `-plugin.tar.gz` are on Maven Central, dated 2026-11-06.
  3.8.0 exists only as Alpha. The Debezium parent pins Kafka 4.3.1.
- Connect base image `quay.io/strimzi/kafka:1.3.1-kafka-4.2.2`. It exists on quay.io, matching
  Strimzi `1.3.1` and broker `apache/kafka:4.2.2`.
- Strimzi CRDs for `kubeconform`: `041-Crd-kafkaconnect` and `047-Crd-kafkaconnector`, both at tag
  `1.3.1`.
- `postgres:17-alpine`, `mikefarah/yq:4.54.3`, connect-api `4.2.2`.

**Names (contract, verbatim)**
- Allowlist file: `src/main/resources/analytics/allowlist.yaml`.
- Identifying-column list: `kit/common/analytics/identifying-columns.txt`.
- Publication and slot: `analytics_<service>`.
- Logins: `cdc_<service>` and `app_<service>`.
- Heartbeat table: `platform.cdc_heartbeat`.
- Analytics database: `analytics`, with schemas `raw` and `report`; tables
  `raw.<context>_<table>`; GUC `app.tenant`.
- SMT class: `com.elioo.analytics.smt.HmacHash`.
- Roles: `analytics-viewer` and `analytics-admin`.
- Topics: `cdc.<context>.<table>` and `cdc.signal.<service>`, plus `connect.configs`,
  `connect.offsets` and `connect.status`.
- In every database identifier, a `-` in `<service>` or `<alias>` becomes `_` (plan 3's aliases, such as
  `appointment-hosp`, hold dashes).

**Topics** (in `platform/kafka/strimzi/topics/`, never created by a client)

| Topic | Policy | Partitions | Other |
|---|---|---|---|
| `cdc.<context>.<table>` | delete | 6 | `retention.ms: 604800000`, replicas 3, `min.insync.replicas: 2` |
| `cdc.signal.<service>` | delete | 1 | `retention.ms: 604800000` |
| `cdc.heartbeat.<service>` | delete | 1 | `retention.ms: 86400000` |
| `connect.configs` | compact | 1 | |
| `connect.offsets` | compact | 25 | |
| `connect.status` | compact | 5 | |

**Source connector** (`analytics-source-<service>[-<alias>]`, rendered)
- `connector.class=io.debezium.connector.postgresql.PostgresConnector`,
  `plugin.name=pgoutput`, `topic.prefix=<service>`.
- `publication.name=analytics_<service>`, `publication.autocreate.mode=disabled`.
- `slot.name=analytics_<service>` (`analytics_<service>_<alias>` for a database other than
  `main`). `slot.failover` comes from `CDC_SLOT_FAILOVER`, default `false`.
- `snapshot.mode=when_needed`, `decimal.handling.mode=string`.
- `heartbeat.interval.ms=30000`, `heartbeat.topics.prefix=cdc.heartbeat`, and
  `heartbeat.action.query=UPDATE platform.cdc_heartbeat SET beat_at = now() WHERE id = '<alias>'`.
- `signal.enabled.channels=kafka`, `signal.kafka.topic=cdc.signal.<service>`,
  `signal.kafka.groupId=cdc-signal-<service>`, `read.only=true`.
- `table.include.list` and `column.include.list` come from the allowlist, plus
  `platform.cdc_heartbeat` (`id`, `beat_at`).
- Converters: `JsonConverter` with `schemas.enable=true` on key and value.

**SMT chain on the source.** Every transform carries predicate `isData`, a `TopicNameMatches` on
`<service>\..*`:
1. `unwrap`: `io.debezium.transforms.ExtractNewRecordState`, `add.fields=op,source.ts_ms`,
   `delete.tombstone.handling.mode=rewrite`. This yields `__op`, `__source_ts_ms` and `__deleted`.
2. `tenant` (tenancy only): `com.elioo.analytics.smt.TenantId`.
3. `keep`: `com.elioo.analytics.smt.KeepStoredValues`.
4. `hash`: `com.elioo.analytics.smt.HmacHash`.
5. `route`: `io.debezium.transforms.ByLogicalTableRouter`, with
   `topic.regex=^<service>\.[^.]+\.([^.]+)$`, `topic.replacement=cdc.<context>.$1` and
   `key.enforce.uniqueness=false`.

**Sink connector** (`analytics-sink-<service>`, rendered)
- `connector.class=io.debezium.connector.jdbc.JdbcSinkConnector`, with
  `topics` = every `cdc.<context>.<table>` of the allowlist plus `cdc.<context>.cdc_heartbeat`.
- `connection.url=jdbc:postgresql://<host>:5432/analytics?stringtype=unspecified`,
  `connection.username=sink_analytics`.
- `insert.mode=upsert`, `primary.key.mode=record_key`, `delete.enabled=false`,
  `schema.evolution=basic`.
- Transform `raw`: `org.apache.kafka.connect.transforms.RegexRouter`, `regex=cdc\.([^.]+)\.([^.]+)`,
  `replacement=$1_$2`. Then `collection.name.format=raw.${topic}`.

**Secrets** never appear in a rendered config:
- compose uses `config.providers=file` (`org.apache.kafka.common.config.provider.FileConfigProvider`),
  reading `/opt/kafka/external-configuration/analytics/<file>.properties`;
- Strimzi uses `config.providers=secrets` (`io.strimzi.kafka.KubernetesSecretConfigProvider`),
  reading `${secrets:<namespace>/<secret>:<key>}`.
- The HMAC system key is base64 of at least 32 bytes. The per-tenant key is
  `HMAC-SHA256(systemKey, utf8(tenantId))`, and a value hashes to lowercase hex
  `HMAC-SHA256(key, utf8(text))`.

**Analytics database roles** (created by `platform/analytics/compose/init-analytics.sql`):
- `migrator_analytics` owns the schemas `raw` and `report`, and the report tables.
- `raw_owner` (NOLOGIN, no `CREATE` on `raw`) owns every raw table.
- `sink_analytics` is a member of `raw_owner`. It can add columns but never create a table.
- `app_analytics` owns nothing. It holds `SELECT`/`DELETE` on raw and `SELECT`/`INSERT`/`UPDATE`/
  `DELETE` on report.

**Freshness and operations**
- Heartbeat every 30 s. Report refresh `PT1M` by default (`elioo.analytics.refresh-interval`).
- The smoke's bound from booking to report is 150 s.
- Retained-WAL alert at 2 GB. `max_slot_wal_keep_size` is `8GB` on Kubernetes and `1GB` in
  compose.
- Every service database runs `wal_level=logical`.

**Routes.** `GET /api/v1/analytics/analytics-viewer/<report>?from&to&…` and
`GET /api/v1/analytics/analytics-admin/<report>?from&to&…`. The admin route is a platform route
when tenancy is on.

**Rulings** (A§7 choices, and two places where the spec cannot hold as written). Each is recorded
in P52 (Task 1):
- **R1 replica identity.**
  - Postgres 17 requires a column list to include every replica identity column for
    `UPDATE`/`DELETE`, so `REPLICA IDENTITY FULL` would force every column into the list. That
    defeats A§5.1's "an unlisted column never leaves the database".
  - Ruling: replica identity stays `DEFAULT` (the primary key), column lists stay, and the
    allowlist must list the primary key.
  - The SMT `KeepStoredValues` turns a hard delete into "key + `__deleted`" and drops
    unchanged-TOAST placeholders, so the sink's upsert leaves stored values in place (A§5.1's
    intent).
- **R2.** `snapshot.mode=when_needed` from the first start. A§5.3 says `initial`, but
  `when_needed` does the initial snapshot too, and A§5.1 needs it after a lost slot.
- **R3.** There is no signal table. Incremental snapshots run through the Kafka channel with
  `read.only=true`. A§5.7's "signal table" is dropped, because A§5.3 says none is needed. Fallback
  if Debezium refuses (Task 7 proves it): `platform.cdc_signal`, created by `CdcPublication`.
- **R4.** Debezium creates the slot on first start. The migrator creates the publication and the
  login, and grants column-level `SELECT` on exactly the allowlisted columns.
- **R5.** Without tenancy, the source schema is the context name (the `<context>` argument).
- **R6.** `tenant_id` is set by the platform SMT `TenantId` from the pre-routing topic's schema
  (`t_north_east` → `north-east`), on both key and value. The router only merges topics.
- **R7.** `platform.cdc_heartbeat(id text primary key, beat_at timestamptz, tenant_id text null)`.
  - `id` is the database alias (`main` by default).
  - The table is in the publication and the include list. It flows to
    `raw.<context>_cdc_heartbeat` and drives `elioo.analytics.raw.lag`.
  - With tenancy it has RLS (contract) plus a policy for `cdc_<service>`.
- **R8.** A database other than the main one (a tenant's own database) gets its own source
  connector `analytics-source-<service>-<alias>` and slot `analytics_<service>_<alias>`, because
  slot names are cluster-wide. Publication names stay `analytics_<service>`.
- **R9.** `allowlist.lock` records the published columns and hashed columns per version, and
  `./gradlew analyticsAllowlistLock` writes it.
  - A drop, a rename or an un-hash at the same version fails the build.
  - A hashed column needs no identifying reason.
  - Tables from `ref/`, `platform/` or the kit's infrastructure tables are refused.
- **R10.** `AnalyticsAllowlistTest` reads the changelogs statically (a unit test, no Docker), for
  the formatted-SQL subset §10 allows.
- **R11.** Analytics roles as above.
  - The RLS policy is `USING (current_setting('app.tenant', true) IN (tenant_id, '*'))`; `*` is
    the all-tenants marker, set only by kit code for the admin route and the refresh job. A slug
    can never be `*`.
  - The sink has its own `USING (true)` policy.
  - Tenancy-only changesets carry the Liquibase context `tenancy`, and every other changeset
    `single,tenancy`.
- **R12.** Report refresh is incremental.
  - Every raw table carries `__ingested_at`, set by the trigger `raw.touch_ingested_at()`.
  - The job re-reads rows ingested since `watermark − 2 minutes`.
  - A `<report>_src` table remembers which (doctor, day) each source row was counted in, so a
    reschedule moves the count.
  - The run holds `pg_try_advisory_xact_lock`. Days are UTC dates.
- **R13.** Routes use P20's role segment, `analytics-viewer` and `analytics-admin` (A§5.5 shows
  `/api/v1/analytics/<report>`).
- **R14.** The analytics database down answers 503 `DOWNSTREAM_UNAVAILABLE`, as A§6 says. P38's
  `DATABASE_ERROR` (500) stays for every other service: analytics is a copy fed from elsewhere,
  so it behaves as a dependency.
- **R15.** One Connect image serves both compose and Strimzi (`KafkaConnect.spec.image`), with no
  Strimzi `build`. The SMT jar is compiled `--release 17`.
- **R16.** `render-connector.sh <allowlist> <service> <context> [--tenancy] [--database <alias>]
  [--format json|strimzi] [--out <dir>]`.
  - It is Python 3 with PyYAML behind a bash entry. Connection values come from the environment.
  - Rendered configs are committed beside the analytics service, and `check-skill.sh` re-renders
    and compares them.
- **R17.** The kit's compose files run `wal_level=logical` for every service, so a service can join
  analytics without a database restart.
- **R18.** With tenancy, the analytics service uses plan 1's tenancy layer for identity only
  (`elioo.tenancy.isolation=rls`, built by plan 1 Task 16): no placements, no tenant transactions, and its
  own `SET LOCAL app.tenant`.
- **R19.** On a `removed` tenant event, the delete runs under `SET LOCAL app.tenant = '<slug>'`, so
  RLS itself bounds it to that tenant.

## Review Focus

1. **Un-hashing an id at the same allowlist version** (moving `patient_id` from `hash` to plain).
   The raw id would start flowing without anyone noticing a contract change. Expected: the build
   fails like a drop (Task 2, `unhashingAColumnNeedsAVersionBump`).
2. **A new tenant's first rows written right after its migration.** If the tables joined the
   publication after the migrator reported success, those rows would never stream. Expected: the
   tables are in the publication before `afterTenantSchema` returns, so before plan 1 reports
   `succeeded` (Task 3, `tenantTablesArePublishedBeforeTheStepReturns`).
3. **A hard delete at the source** (offboarding purge, a rare `DELETE`). Expected: the `raw` row
   keeps its values with `__deleted = true`, and is not overwritten with nulls (Task 7,
   `hardDeleteKeepsStoredValues`).
4. **A rescheduled appointment.** Expected: its count moves from the old day to the new one, and
   the old day is not left counting it (Tasks 9 and 10, `rescheduleMovesTheCount`).
5. **A tenant slug with a dash** (`north-east` ↔ schema `t_north_east`). Expected: rows land as
   `tenant_id = 'north-east'`, the per-tenant key is derived from `north-east`, and that tenant's
   viewer sees them (Task 4, `schemaUnderscoreBecomesSlugDash`; Task 8, `dashedSlugViewerSeesOwnRows`).

---

### Task 1: Preconditions, versions and P52

**Files:**
- Create `tests/analytics/tenancy.env`. It holds the names plan 3 chose for its tenancy demos (see
  Step 2). It is sourced by Task 13's smoke.
- Modify `S/decisions.md`: add `## P52 Analytics through change data capture` and set
  `## Next id:` to `P53` unless it is already higher. The entry has:
  - `Status: accepted`, `Decided: 2026-12-08`, `Proposed: 2026-12-08`;
  - `Evidence`, `Today`, `Change`, `Cost`, `Lean: accept`, in the existing format;
  - `Guide section: 9, 10, 16, 19`;
  - `Spec:` the spec path;
  - `Versions:` the values in Global Constraints with their check date;
  - `Rulings:` R1–R19, one line each.

**Interfaces:**
- Consumes (plan 1):
  - the `migrate` run mode (`--elioo.migrate=deploy|watch`) and the `platform` schema;
  - the changelog folders `kit/common/tenancy/src/main/resources/db/changelog/{tenant,ref,platform}/`,
    Postgres 17 test images, and the harness modifier `--tenancy`;
  - the migrate hook `MigrationStep` (`core/migrate/`, plan 1 Task 8, R19): `void afterDatabase(Connection
    migrator, String databaseAlias)` and `void afterTenantSchema(Connection migrator, String tenantId, String
    schema)`, beans run in `@Order` order; `afterDatabase` after a database's changelogs (alias `main`
    without tenancy), `afterTenantSchema` in `deploy` and `watch` after each tenant schema, before that
    tenant's result is published (plan 1 Tasks 12 and 15);
  - `elioo.tenancy.isolation=rls` and the harness's `lay_tenancy_layer <svc> <stack> rls` (plan 1 Task 16);
  - the platform-route property `elioo.tenancy.platform-routes` (plan 1 Task 4).
- Consumes (plan 2): `platform/tenant-registry`, `platform.tenant.v1`, `build-tenant-registry.sh --image`.
- Consumes (plan 3): the tenancy overlay `docker-compose.tenancy.yml`, its tenants `acme` and `beta`
  (shared database), `hosp` (own database) and `partner` (api-client), its platform route groups, the smoke,
  and `tests/tenancy/lib/registry.sh` with `tenant_token <slug> <user>`.
- Produces: `tests/analytics/tenancy.env` with exactly these keys and values:
  - `TENANCY_DEMO=demo`;
  - `TENANCY_COMPOSE_FILES="-f docker-compose.yml -f docker-compose.tenancy.yml"`;
  - `TENANT_A=acme`, `TENANT_B=beta` (slugs on the shared database);
  - `TENANT_A_HOST=acme.localhost` (a `realm` tenant calls on its host), `TENANT_B_HOST=app.localhost`
    (an `organization` tenant calls on the shared host);
  - `TENANT_OWN_DB_ALIAS=appointment-hosp` (plan 3 Task 14's alias for `hosp`'s appointment database);
  - `TENANT_TOKEN_FN=tenant_token`, `TENANT_TOKEN_LIB=tests/tenancy/lib/registry.sh`.
- Produces: the master changelog paths, recorded in Task 2's `ChangelogSchema.MASTERS`.

- [ ] **Step 1: Prove plans 1–3 landed.** Run in the worktree:
  ```bash
  git log --oneline main..HEAD | grep -E 'tenan|migrate|gateway' | head
  grep -rln 'elioo.migrate' "$S/kit" | head -3
  ls "$S"/kit/common/tenancy/src/main/resources/db/changelog/{tenant,ref,platform}
  grep -rn 'postgres:16' "$S/kit" demo demo-servlet | head -1
  ls "$S/platform/tenant-registry" tests/tenancy demo/docker-compose.tenancy.yml
  grep -c 'interface MigrationStep' "$S"/kit/common/src/main/java/*/core/migrate/MigrationStep.java
  grep -rc 'isolation' "$S"/kit/common/tenancy/src/main/java/*/core/tenancy/TenancyProperties.java
  grep -c 'tenant_token' tests/tenancy/lib/registry.sh
  bash scripts/build-sample.sh --stack servlet --tenancy --kit-only
  bash scripts/build-sample.sh --stack servlet --tenancy-rls --kit-only
  ```
  Expected:
  - commits from all three plans;
  - files naming `elioo.migrate`;
  - the three folders;
  - no `postgres:16`;
  - the registry, the tenancy smoke and the overlay exist;
  - `MigrationStep`, `isolation` and `tenant_token` each found (1 or more);
  - two `ok   sample kit-only…` lines.

  Any miss: stop and report which plan is incomplete. Do not plan around it.
- [ ] **Step 2: Write `tests/analytics/tenancy.env`** with the values above. Check each against what
  plan 3 built (`demo/docker-compose.tenancy.yml`'s header and tenant files, `tests/tenancy/lib/registry.sh`).
  A name that differs means plan 3 differs from its plan: stop and report it, never patch plan 1's or plan
  3's code here.
- [ ] **Step 3: Pin the versions.** Run:
  ```bash
  for a in debezium-connector-postgres debezium-connector-jdbc; do
    curl -sfI https://repo1.maven.org/maven2/io/debezium/$a/3.7.1.Final/$a-3.7.1.Final-plugin.tar.gz | head -1
    curl -sf https://repo1.maven.org/maven2/io/debezium/$a/3.7.1.Final/$a-3.7.1.Final-plugin.tar.gz | shasum -a 256
  done
  curl -sf "https://quay.io/api/v1/repository/strimzi/kafka/tag/?specificTag=1.3.1-kafka-4.2.2" | grep -c '"name"'
  ```
  Expected: two `HTTP/1.1 200` lines, two SHA-256 sums (record both in P52; Task 6's Dockerfile
  pins them), and `1`.
- [ ] **Step 4:** Write P52, then run `bash scripts/check-skill.sh decisions`. Expected: `ok decisions`.
- [ ] **Step 5:** Commit `feat(skill): P52 analytics through CDC — preconditions, versions, rulings`.

### Task 2: The allowlist contract and `AnalyticsAllowlistTest`

**Files:**
- Create `S/kit/common/analytics/src/main/java/{{rootPath}}/core/analytics/Allowlist.java`:
  ```java
  public record Allowlist(int version, Map<String, Table> tables) {
      public record Table(List<String> columns, List<String> hash, Map<String, String> reasonIdentifying) {}
      public static Allowlist load(InputStream yaml);          // SnakeYAML; keys version, tables, columns, hash, reason-identifying
      public static Optional<Allowlist> fromClasspath();       // analytics/allowlist.yaml; empty when absent
  }
  ```
  `load` throws `IllegalArgumentException` naming the key, for any of these:
  - an unknown key;
  - a version below 1;
  - an empty `columns`;
  - a table or column name that does not match `[a-z][a-z0-9_]{0,62}`.
- Create `S/kit/common/analytics/src/test/java/{{rootPath}}/core/analytics/ChangelogSchema.java`.
  - `static ChangelogSchema read(Path resources)` follows `MASTERS` (the master changelog paths
    from Task 1, in plan 1's apply order) through `include`/`includeAll`, in order.
  - It parses formatted SQL statements: `CREATE TABLE` (columns, inline or `CONSTRAINT … PRIMARY
    KEY (…)`), `ALTER TABLE … ADD COLUMN | DROP COLUMN | RENAME COLUMN … TO … | RENAME TO …`, and
    `DROP TABLE`.
  - It strips the schema qualifier and records each table's folder (`tenant`, `ref`, `platform` or
    root).
  - API:
    - `Optional<TableShape> table(String name)`;
    - `record TableShape(String folder, Set<String> columns, List<String> primaryKey)`.
  - An `ALTER TABLE` naming an allowlisted table in a form it cannot read throws, naming the
    changeset.
- Create `S/kit/common/analytics/src/test/java/{{rootPath}}/core/analytics/AnalyticsAllowlistTest.java`.
  - Its tests are listed in Steps 1 and 5.
  - Without `analytics/allowlist.yaml`, every test is skipped (`Assumptions`): no allowlist, nothing
    leaves.
  - `writeLock()` is enabled only with `-Danalytics.lock.write=true`. It writes the lock, and fails
    instead when a column would leave or be un-hashed at the same version.
- Create `S/kit/common/analytics/identifying-columns.txt`. One lowercase name or `*` glob per line,
  and `#` comments. Exactly:
  - `full_name first_name last_name middle_name maiden_name name_prefix`
  - `email email_address *_email phone phone_number *_phone mobile mobile_number`
  - `address street street_address postcode postal_code zip`
  - `notes note comment comments free_text reason description`
  - `date_of_birth dob birth_date`
  - `national_id ssn passport_number insurance_number medical_record_number mrn ip_address`
  - `user_id created_by updated_by`
- Create `S/kit/common/analytics/gradle/analytics.gradle`. It registers `analyticsAllowlistLock`:
  a `Test` task filtered to `AnalyticsAllowlistTest.writeLock`, with `systemProperty
  'analytics.lock.write', 'true'`. It also puts `src/main/resources/analytics/` into the jar (the
  published file, A§6a).
- Modify `scripts/build-sample.sh`. Add the modifier `--analytics` (with the default mode or
  `--violation`; a fixture holding `ANALYTICS` turns it on), log suffix `analytics`. It lays down:
  - `kit/common/analytics/` with the `analytics/` prefix stripped;
  - `identifying-columns.txt` → `$SVC/src/test/resources/analytics/identifying-columns.txt`;
  - `gradle/analytics.gradle`, applied from the service build;
  - `tests/sample/analytics/allowlist.yaml` and `allowlist.lock` →
    `$SVC/src/main/resources/analytics/`.
- Create `tests/sample/analytics/allowlist.yaml`:
  - table `{{table}}`: columns `[id, {{owner_table}}_id, type, value, created_at, updated_at,
    deleted_at]`;
  - `hash: [{{owner_table}}_id]`, version 1;
  - plus its `allowlist.lock`.
- Create the violation fixtures, each with `ANALYTICS`, `files/` or `apply.sh`, and `EXPECT`:
  - `tests/sample/violations/common/analytics_rename_needs_version/`.
    - `apply.sh` appends a changeset `ALTER TABLE {{schema}}.{{table}} RENAME COLUMN type TO kind`
      to the master changelog.
    - It changes `type` to `kind` in `allowlist.yaml` and leaves `version: 1`.
    - EXPECT `renamedOrDroppedColumnNeedsVersionBump`, then `vital_sign.type`.
  - `tests/sample/violations/common/analytics_identifying_without_reason/`. Adds `created_by` to
    `columns`. EXPECT `identifyingColumnsNeedAReason`, then `vital_sign.created_by`.

**Interfaces:**
- Consumes: Task 1's master changelog paths.
- Produces: `Allowlist`, `Allowlist.Table`, `Allowlist.fromClasspath()` (Task 3);
  `allowlist.lock` (YAML: `version: <n>`, `columns: [<table>.<column>…]`, `hashed: […]`), the
  published contract.

- [ ] **Step 1: Write the failing tests** in `AnalyticsAllowlistTest`. Each case runs against its own
  temp resources tree (`@TempDir`, changelog fixtures written inline), except
  `serviceAllowlistHolds`, which reads the real `src/main/resources`:
  ```java
  @Test void serviceAllowlistHolds()                          // all checks below against the service's own files
  @Test void allowlistedTablesAndColumnsExistInChangelogs()  // "appointment.reasonx not in the changelogs"
  @Test void primaryKeyColumnsAreAllowlisted()                // R1: "appointment.id is the primary key and must be listed"
  @Test void hashedColumnsAreAllowlisted()                    // hash ⊆ columns
  @Test void identifyingColumnsNeedAReason()                  // created_by without reason → names "appointment.created_by"
  @Test void hashedIdentifyingColumnNeedsNoReason()           // user_id under hash → passes
  @Test void blankReasonIsRefused()
  @Test void infrastructureAndSharedTablesAreRefused()        // outbox_event, idempotency_key, cdc_heartbeat, any ref/ or platform/ table
  @Test void renamedOrDroppedColumnNeedsVersionBump()         // lock v1 has appointment.type, allowlist v1 lacks it → names "appointment.type"
  @Test void unhashingAColumnNeedsAVersionBump()              // lock v1 hashed patient_id, allowlist v1 lists it plain
  @Test void versionBumpAllowsTheRename()                     // allowlist v2 + lock v1 → only "allowlist.lock is stale: run ./gradlew analyticsAllowlistLock"
  @Test void addedColumnOnlyAsksForTheLock()                  // same version, superset → stale-lock message, not the rename message
  @Test void versionNeverGoesDown()
  ```
  For `ChangelogSchema`, write `ChangelogSchemaTest`:
  - `renameColumnFollowsOrder` (create, rename, add: final set exact);
  - `primaryKeyFromConstraint`;
  - `tenantFolderTablesAreUnqualified`;
  - `unreadableAlterOnAllowlistedTableThrows`.
- [ ] **Step 2:** Run `bash scripts/build-sample.sh --analytics`. Expected: `FAIL sample: …` (no
  `--analytics` yet). Then add the modifier and run it again. Expected: a build failure in
  `AnalyticsAllowlistTest`, because the classes do not exist yet.
- [ ] **Step 3:** Implement `Allowlist`, `ChangelogSchema`, `AnalyticsAllowlistTest`'s checks, the
  identifying list, `analytics.gradle` and the harness modifier.
  - Identifying matching is case-insensitive, with `*` matching `[a-z0-9_]*`.
  - Failure messages name `<table>.<column>`, the rule, and the fix ("add it under
    reason-identifying with a reason", "raise version and run ./gradlew analyticsAllowlistLock").
- [ ] **Step 4:** Run on both stacks:
  - `bash scripts/build-sample.sh --analytics`
  - `bash scripts/build-sample.sh --stack servlet --analytics`

  Expected: `ok   sample full+analytics`, with the new tests counted.
- [ ] **Step 5:** Run both violation fixtures on both stacks, then plain
  `bash scripts/build-sample.sh`. Expected:
  - the fixtures: `ok   sample --violation analytics_rename_needs_version+analytics` and
    `ok   sample --violation analytics_identifying_without_reason+analytics`;
  - the plain run: `ok`, with no `Analytics` class in the render
    (`grep -rl Analytics build/sample/services` is empty).
- [ ] **Step 6:** Commit `feat(kit): analytics allowlist contract and AnalyticsAllowlistTest (P52)`.

### Task 3: The migrator keeps the publication (`CdcPublication`)

**Files:**
- Create `S/kit/common/analytics/src/main/java/{{rootPath}}/core/analytics/CdcSettings.java`:
  ```java
  @ConfigurationProperties("elioo.analytics")
  public record CdcSettings(boolean enabled, String service, String sourceSchema, String databaseAlias,
                            String cdcPassword, String replicationGrant) {}
  // defaults: enabled=false, service=${spring.application.name}, sourceSchema={{schema}}, databaseAlias=main,
  // cdcPassword=${ANALYTICS_CDC_PASSWORD:}, replicationGrant=attribute (or a role name, e.g. rds_replication)
  ```
- Create `…/core/analytics/CdcPublication.java`:
  ```java
  public final class CdcPublication {
      public CdcPublication(Allowlist allowlist, CdcSettings settings, boolean tenancy)
      public static String publicationName(String service)          // "analytics_" + service.replace('-', '_')
      public static String loginName(String service)                // "cdc_" + …
      public void applyDatabase(Connection c) throws SQLException
      public void applyTenantSchema(Connection c, String tenantId, String schema) throws SQLException
  }
  ```
  `applyDatabase` does, in one transaction:
  1. Create `cdc_<service>` if missing, `LOGIN` plus `REPLICATION` or `GRANT <replicationGrant>`,
     and set its password every run. A blank `cdcPassword` throws `IllegalStateException`: "set
     ANALYTICS_CDC_PASSWORD".
  2. Seed `platform.cdc_heartbeat` row `id = <alias>`. Grant `cdc_<service>` `SELECT, UPDATE` on
     it. With tenancy, add the policy `cdc_heartbeat_<service>` `TO cdc_<service> USING (true) WITH
     CHECK (true)` if absent.
  3. Check every allowlisted table: it has a primary key and `relreplident = 'd'`. Otherwise throw,
     naming it.
  4. Revoke and re-grant column-level `SELECT (<columns>)` on each allowlisted table, and `USAGE` on
     its schema. Without tenancy the schema is `sourceSchema`; with tenancy it is every
     `^t_[a-z][a-z0-9_]{1,30}$` schema in `pg_namespace` that holds the table.
  5. `CREATE PUBLICATION` if absent, else `ALTER PUBLICATION … SET TABLE`, with
     `platform.cdc_heartbeat (id, beat_at)` and each table with its column list.

  `applyTenantSchema` grants the same in `schema` and runs `ALTER PUBLICATION … ADD TABLE` for the
  tables of that schema not yet in `pg_publication_tables`. It is idempotent.

  Identifiers are quoted with `"` after matching `[a-z][a-z0-9_]{0,62}`. The password is a
  literal, escaped through `quote_literal` server-side (`SELECT format('… PASSWORD %L', ?)`). No
  string-built SQL from unchecked input.
- Create `…/core/analytics/CdcMigrationStep.java`. It implements `MigrationStep`,
  `@ConditionalOnProperty("elioo.analytics.enabled")`, and delegates to `CdcPublication`. Without
  an allowlist it logs INFO "no analytics allowlist: nothing published" and does nothing. With tenancy,
  plan 1 passes its alias names: the alias equal to `elioo.tenancy.platform-database` is this plan's
  `main` database (heartbeat id `main`, no slot suffix); every other alias is R8's own database.
- Create `S/kit/common/analytics/src/main/resources/db/changelog/platform/create-cdc-heartbeat-table.sql`:
  - `platform.cdc_heartbeat (id character varying(32) NOT NULL PRIMARY KEY, beat_at timestamp with
    time zone NOT NULL, tenant_id character varying(32))`;
  - the comments §10 requires;
  - a second changeset with `context:tenancy` that enables RLS with the contract's `app.tenant`
    policy.

  The harness includes it in plan 1's `platform/db.changelog-platform.yaml` with `--analytics --tenancy`.
  Without tenancy there is no `platform/` master: it is included from `db.changelog-master.yaml`, and its
  first changeset runs `CREATE SCHEMA IF NOT EXISTS platform` (owned by the migrator).
- Create `S/kit/common/analytics/src/integrationTest/java/{{rootPath}}/integration/analytics/CdcPublicationIntegrationTest.java`.
  - It uses its own `PostgreSQLContainer("postgres:17-alpine").withCommand("postgres", "-c",
    "wal_level=logical")` and plain JDBC as the superuser (the migrator's stand-in), with no Spring
    context.
  - The schema `clinic` holds `appointment (id uuid primary key, doctor_id uuid, reason text,
    starts_at timestamptz)` and `platform.cdc_heartbeat`.
- Modify both `S/kit/<stack>/docker-compose.yml`: give the `postgres` service
  `command: ["postgres", "-c", "wal_level=logical", "-c", "max_slot_wal_keep_size=1GB"]` (R17).
- Create `S/kit/common/analytics/src/main/resources/analytics.properties`:
  ```properties
  elioo.analytics.enabled=${ANALYTICS_ENABLED:false}
  elioo.analytics.cdc-password=${ANALYTICS_CDC_PASSWORD:}
  elioo.analytics.database-alias=${ANALYTICS_DATABASE_ALIAS:main}
  elioo.analytics.replication-grant=${ANALYTICS_REPLICATION_GRANT:attribute}
  ```
  The harness imports it as it imports `messaging.properties`.

**Interfaces:**
- Consumes: `Allowlist` (Task 2) and `MigrationStep` (plan 1 Task 8, checked in Task 1).
- Produces:
  - `CdcPublication.publicationName/loginName`;
  - the heartbeat row `id = <alias>`;
  - the environment `ANALYTICS_ENABLED`, `ANALYTICS_CDC_PASSWORD` and `ANALYTICS_DATABASE_ALIAS`
    (Task 12's demos).

- [ ] **Step 1: Write the failing tests** in `CdcPublicationIntegrationTest`:
  ```java
  @Test void publicationListsExactlyTheAllowlistedColumns()
      // pg_publication_tables.attnames for clinic.appointment == [id, doctor_id, starts_at]; reason absent
  @Test void heartbeatIsPublishedAndWritableByTheCdcLoginOnly()
      // as cdc_clinic: UPDATE platform.cdc_heartbeat … WHERE id='main' succeeds; UPDATE clinic.appointment → permission denied
  @Test void cdcLoginReadsOnlyAllowlistedColumns()
      // as cdc_clinic: SELECT id, doctor_id FROM clinic.appointment works; SELECT reason → permission denied
  @Test void cdcLoginHasReplication()                        // rolreplication = true
  @Test void reapplyAfterAllowlistChangeSetsTheNewList()     // drop doctor_id from allowlist → attnames [id, starts_at]; grant gone
  @Test void tableWithoutPrimaryKeyIsRefused()               // message names clinic.nokey
  @Test void blankPasswordIsRefused()
  @Test void tenantSchemasArePublishedAndGranted()           // tenancy=true, schemas t_acme and t_north_east: both in the publication
  @Test void tenantTablesArePublishedBeforeTheStepReturns()  // new schema t_new: after applyTenantSchema returns, pg_publication_tables has t_new.appointment
  @Test void applyTenantSchemaTwiceIsHarmless()
  @Test void infrastructureTablesAreNeverPublished()         // outbox_event and idempotency_key in clinic stay out
  ```
- [ ] **Step 2:** Run `bash scripts/build-sample.sh --analytics` (the integration tests are part of
  `build`). Expected: FAIL, because `CdcPublication` does not exist.
- [ ] **Step 3:** Implement `CdcSettings`, `CdcPublication`, `CdcMigrationStep`, the changelog,
  `analytics.properties`, and the compose `command`.
- [ ] **Step 4:** Run, on both stacks:
  - `bash scripts/build-sample.sh --analytics`;
  - `bash scripts/build-sample.sh --stack servlet --analytics`;
  - `bash scripts/build-sample.sh --stack servlet --analytics --tenancy`.

  Expected: `ok`, with the 11 new tests passing.
- [ ] **Step 5:** Commit `feat(kit): migrator keeps the analytics publication, CDC login and heartbeat (P52)`.

### Task 4: The platform SMTs (`platform/analytics/smt/`)

**Files:**
- Create `S/platform/analytics/smt/settings.gradle` and `build.gradle`:
  - plugin `java-library`;
  - `compileOnly org.apache.kafka:connect-api:4.2.2` and `connect-transforms:4.2.2`, the same on
    `testImplementation`;
  - JUnit 5 and AssertJ from the kit catalog's versions, copied literally;
  - `options.release = 17`;
  - jar name `elioo-analytics-smt.jar`.
- Create `S/platform/analytics/smt/src/main/java/com/elioo/analytics/smt/HmacHash.java`:
  ```java
  public class HmacHash<R extends ConnectRecord<R>> implements Transformation<R> {
      // config: hmac.key (PASSWORD, base64, ≥ 32 bytes after decoding else ConfigException "hmac.key must be at least 32 bytes"),
      //         columns (LIST of <table>.<column>), tenant.field (STRING, default "" = system key)
      static String hash(byte[] key, String text)           // lowercase hex HMAC-SHA256
      static byte[] tenantKey(byte[] systemKey, String tenantId)
  }
  ```
  - The table is the last `.` segment of the record's topic.
  - It hashes the listed fields in the key `Struct` and the value `Struct`.
  - Text is `String.valueOf` for strings and integral numbers. A `byte[]` or `Struct` field throws
    `DataException`.
  - `null` stays `null`.
  - The field's schema becomes `STRING`, keeping its optionality.
  - With `tenant.field` set, the key is `tenantKey(systemKey, value.tenant_id)`. When `tenant_id`
    is missing, it uses the system key only for a record of topic `*.cdc_heartbeat`; any other
    record throws `DataException`.
- Create `…/smt/TenantId.java`.
  - It reads the schema from the pre-routing topic `<prefix>.<schema>.<table>`.
  - `t_<x>` → `tenant_id = x.replace('_', '-')`, added as the first field of key and value (STRING,
    required).
  - Schema `platform` passes unchanged.
  - Any other schema throws `DataException("record from schema <s> is neither a tenant nor
    platform")`.
- Create `…/smt/KeepStoredValues.java`.
  - On a value whose `__deleted` is `"true"`, it keeps only the key's fields, `__op`,
    `__source_ts_ms`, `__deleted` and `tenant_id`.
  - On any value, it drops a field whose value equals `unavailable.value.placeholder` (config,
    default `__debezium_unavailable_value`).
  - It builds a new value schema per distinct field set and caches it.

**Interfaces:**
- Produces: the three class names and their config keys (`hmac.key`, `columns`, `tenant.field`,
  `unavailable.value.placeholder`) for Task 5, and the jar `build/libs/elioo-analytics-smt.jar` for
  Task 6.

- [ ] **Step 1: Write the failing tests** (`src/test/java/com/elioo/analytics/smt/`). Test key:
  base64 `AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=`, value
  `0190a1b2-0000-7000-8000-000000000001`.
  ```java
  // HmacHashTest
  @Test void systemKeyVector()            // hash(key, v) == "62193d6a8d37b72f878339367b17f487e58acbf0383b0ff6410f187770a7f2de"
  @Test void tenantKeyVectorAcme()        // tenant "acme" → "d65a0cca399d741976a4b95469fbad94b34561752911aa4eab8ea19baf5e68f3"
  @Test void tenantKeyVectorDashedSlug()  // tenant "north-east" → "53913e47415c30f1338c7c1dfc2842f47a3182e4745b4029e51a9c871befffa2"
  @Test void sameIdDifferentTenantsDiffer()
  @Test void hashedPrimaryKeyIsHashedInKeyAndValue()
  @Test void onlyListedTableIsTouched()   // patient_id in table appointment listed; doctor.patient_id unchanged
  @Test void nullStaysNull()
  @Test void shortKeyIsRefused()          // 16 bytes → ConfigException
  @Test void missingTenantIsRefusedOutsideHeartbeat()
  // TenantIdTest
  @Test void schemaUnderscoreBecomesSlugDash()     // topic appointment.t_north_east.appointment → tenant_id "north-east" on key and value
  @Test void platformSchemaPassesUnchanged()
  @Test void otherSchemaIsRefused()                // appointment.public.appointment → DataException
  // KeepStoredValuesTest
  @Test void deleteKeepsOnlyKeyAndMarkers()        // fields == [tenant_id?, id, __op, __source_ts_ms, __deleted]
  @Test void unavailablePlaceholderIsDropped()
  @Test void ordinaryUpdatePassesUnchanged()
  ```
- [ ] **Step 2:** Run `bash scripts/build-connect-image.sh --test` (created in Task 6). Until then,
  lay out a copy with the wrapper the way `build-sample.sh` does and run `./gradlew test`.
  Expected: compilation failure.
- [ ] **Step 3:** Implement the three classes. `Mac.getInstance("HmacSHA256")` holds a fresh
  instance per call, or a `ThreadLocal`: Connect runs tasks on separate threads.
- [ ] **Step 4:** Run the tests. Expected: 17 PASS.
- [ ] **Step 5:** Commit `feat(platform): analytics SMTs — HmacHash, TenantId, KeepStoredValues (P52)`.

### Task 5: `render-connector.sh`

**Files:**
- Create `S/platform/analytics/render-connector.sh`. It is bash: `set -euo pipefail`, it checks for
  `python3` with PyYAML (else `needs python3 with PyYAML`, exit 2), then runs
  `python3 -I "$(dirname "$0")/render_connector.py" "$@"`.
- Create `S/platform/analytics/render_connector.py`:
  - Usage: `<allowlist> <service> <context> [--tenancy] [--database <alias>] [--format json|strimzi] [--out <dir>]`.
  - It writes:
    - `analytics-source-<service>[-<alias>].json` and `analytics-sink-<service>.json` for `json`
      (Connect REST bodies `{"name", "config"}`);
    - or `.yaml` `KafkaConnector` manifests for `strimzi` (label `strimzi.io/cluster: elioo-connect`).

    The sink is rendered only for alias `main`.
  - Environment, with compose defaults:
    - `CDC_DB_HOST=postgres`, `CDC_DB_PORT=5432`, `CDC_DB_NAME=<service>`;
    - `ANALYTICS_DB_HOST=analytics-postgres`, `KAFKA_BOOTSTRAP=kafka:9092`,
      `K8S_NAMESPACE=kafka`, `CDC_SLOT_FAILOVER=false`.
  - Every value in Global Constraints "Source connector", "SMT chain" and "Sink connector".
  - `table.include.list`:
    - without tenancy: `<context>\.<table>` per table, plus `platform\.cdc_heartbeat`;
    - with tenancy: `t_[a-z0-9_]+\.<table>`.
  - `column.include.list`: the same prefixes with `\.(<col>|<col>…)`.
  - `hash.columns`: `<table>.<column>` from every table's `hash`.
  - `hash.tenant.field=tenant_id` with `--tenancy`.
  - Secrets:
    - `json`: `${file:/opt/kafka/external-configuration/analytics/<service>.properties:cdc.password}`,
      `…/system.properties:hmac.key`, and `…/sink.properties:sink.password`;
    - `strimzi`: `${secrets:<ns>/analytics-cdc-<service>:password}`,
      `${secrets:<ns>/analytics-hmac:key}`, and `${secrets:<ns>/analytics-sink:password}`.
  - Output is sorted by key, so a re-render is byte-identical.
- Create `S/platform/analytics/tests/render-test.sh` and golden files
  `S/platform/analytics/tests/golden/{single,tenancy,own-db}/…` from the fixture
  `tests/golden/allowlist.yaml`. The fixture is the demo's appointment allowlist (Task 12):
  - `appointment`: `[id, doctor_id, patient_id, starts_at, status, created_at, updated_at,
    deleted_at]`, hash `[patient_id]`;
  - `doctor`: `[id, specialty, created_at, updated_at, deleted_at]`.

**Interfaces:**
- Consumes: Task 4's class names and config keys, and the allowlist format.
- Produces: the connector names `analytics-source-<service>[-<alias>]` and
  `analytics-sink-<service>`, and the files Task 6 registers and Task 12 commits.

- [ ] **Step 1: Write the failing checks** in `render-test.sh`. Each prints `ok <name>` or
  `FAIL <name>` and exits 1 on any failure:
  ```
  renders_golden_single        render(allowlist, appointment, appointment) == golden/single
  renders_golden_tenancy       … --tenancy == golden/tenancy (include list t_[a-z0-9_]+\.appointment; tenant transform present)
  renders_golden_own_db        … --tenancy --database own1 → analytics-source-appointment-own1.json, slot analytics_appointment_own1, no sink file
  noSecretValueInRenderedConfig  no "password": "<literal>", every password/key value starts with "${file:" or "${secrets:"
  unlisted_column_absent       "reason" appears nowhere in the source config
  heartbeat_always_included    platform\.cdc_heartbeat in table.include.list; cdc.appointment.cdc_heartbeat in sink topics
  strimzi_format_validates     python3 yaml.safe_load of each .yaml; kind KafkaConnector; spec.class set
  rerender_is_identical        two renders, cmp
  ```
- [ ] **Step 2:** Run `bash S/platform/analytics/tests/render-test.sh`. Expected: FAIL (no script).
  Write the golden files by hand from Global Constraints. They are the spec of the output, not a
  snapshot of it.
- [ ] **Step 3:** Implement `render_connector.py` and the wrapper.
- [ ] **Step 4:** Run `render-test.sh`. Expected: 8 `ok` lines, exit 0.
- [ ] **Step 5:** Commit `feat(platform): render-connector.sh renders source and sink connectors from the allowlist (P52)`.

### Task 6: Kafka Connect in `platform/kafka/`

**Files:**
- Create `S/platform/kafka/connect/Dockerfile`:
  - `FROM quay.io/strimzi/kafka:1.3.1-kafka-4.2.2`, then `USER root`.
  - Download both Debezium `3.7.1.Final` plugin tarballs from Maven Central into
    `/opt/kafka/plugins/` and check the SHA-256 sums Task 1 recorded (`sha256sum -c`).
  - Copy `elioo-analytics-smt.jar` into `/opt/kafka/plugins/elioo-analytics-smt/`.
  - `USER 1001`.
  - Verify `curl` is present (`RUN command -v curl`). If missing, `microdnf install -y curl` and
    record it.
- Create `S/platform/kafka/connect/connect-distributed.properties` (compose):
  - `bootstrap.servers=kafka:9092`, `group.id=elioo-connect`;
  - `config.storage.topic=connect.configs`, `offset.storage.topic=connect.offsets`,
    `status.storage.topic=connect.status`, and the three `*.replication.factor=-1`;
  - JSON converters with `schemas.enable=true`;
  - `plugin.path=/opt/kafka/plugins`;
  - `config.providers=file`,
    `config.providers.file.class=org.apache.kafka.common.config.provider.FileConfigProvider`;
  - `topic.creation.enable=false`.
- Create `S/platform/kafka/connect/register-connectors.sh <dir>`.
  - It waits for `GET /connectors` (180 s).
  - Then, for each `*.json` in `<dir>`, it runs `PUT /connectors/<name>/config` with the body's
    `config`, which is idempotent.
  - It waits until every connector and task reports `RUNNING` (180 s). Otherwise it prints the
    `trace` line and exits 1.
- Create `scripts/build-connect-image.sh [--test] [--image TAG]`:
  - checks for 5 GB free;
  - lays out `platform/analytics/smt` with the Gradle wrapper (as `build-audit.sh` does);
  - `./gradlew test jar`;
  - `docker build -t ${TAG:-elioo-kafka-connect:local}` with the jar staged into the build context;
  - prints `ok   connect image <tag>`.

  `--test` stops after the tests.
- Modify `S/platform/kafka/compose.yml`. Add `kafka-connect` (image
  `${CONNECT_IMAGE:-elioo-kafka-connect:local}`):
  - command `/opt/kafka/bin/connect-distributed.sh /opt/kafka/custom-config/connect-distributed.properties`;
  - port `127.0.0.1:${CONNECT_PORT:-8083}:8083`;
  - `depends_on: kafka-topics` completed;
  - the volume `./connect/secrets:/opt/kafka/external-configuration/analytics:ro`;
  - healthcheck `curl -sf localhost:8083/connectors`.
- Create the Strimzi resources:
  - `S/platform/kafka/strimzi/connect/kafka-connect.yaml`:
    - `KafkaConnect` named `elioo-connect`, annotation
      `strimzi.io/use-connector-resources: "true"`;
    - `version: 4.2.2`, `replicas: 2`, `image: <registry>/elioo-kafka-connect:<tag>` (a
      placeholder the GO-LIVE names);
    - the config keys above with `config.providers=secrets` and
      `config.providers.secrets.class=io.strimzi.kafka.KubernetesSecretConfigProvider`;
    - `authentication` scram-sha-512 as user `kafka-connect`;
    - `metricsConfig` from a `connect-metrics` ConfigMap.
  - `connect/rbac.yaml`: a `Role` with `get` on secrets `analytics-hmac`, `analytics-sink` and
    `analytics-cdc-*` (listed by name per service), and a `RoleBinding` to service account
    `elioo-connect-connect`.
  - `connect/connect-metrics.yaml`.
  - `users/kafka-connect.yaml`, with ACLs:
    - all on topic prefix `connect.`;
    - Write and Describe on prefix `cdc.`;
    - Read/Describe on prefix `cdc.signal.`;
    - group `elioo-connect`, prefix `connect-analytics-sink-`, prefix `cdc-signal-`.
  - Topics `topics/connect.configs.yaml`, `connect.offsets.yaml` and `connect.status.yaml` (Global
    Constraints table).
  - Add them all to `strimzi/kustomization.yaml` and `one-node/kustomization.yaml`. The one-node
    patch sets `KafkaConnect` `/spec/replicas` to 1.
- Modify `S/platform/kafka/check-manifests.sh`: add the CRDs `041-Crd-kafkaconnect` and
  `047-Crd-kafkaconnector`.
- Modify `scripts/check-skill.sh` `check_platform_kafka`:
  - the new files must exist;
  - topic branches:
    - `connect.*`: `cleanup.policy: compact`, partitions 1/25/5 by name;
    - `cdc.signal.*`: delete, 1 partition, `retention.ms: 604800000`;
    - `cdc.heartbeat.*`: delete, 1 partition, `retention.ms: 86400000`;
    - `cdc.*.*`: delete, 6 partitions, `retention.ms: 604800000`, replicas 3,
      `min.insync.replicas: 2`;
  - the Dockerfile `FROM` must name `strimzi/kafka:1.3.1-kafka-4.2.2`, the same Kafka version as
    the `apache/kafka` tag check.
- Modify `scripts/build-demo-images.sh`: run `bash scripts/build-connect-image.sh --image
  "${CONNECT_IMAGE:-elioo-kafka-connect:local}"` with the other platform images.
- Modify `S/platform/kafka/README.md` and `GO-LIVE.md`. Cover:
  - Connect;
  - the image build and push;
  - the secrets (`analytics-hmac` key `key`, `analytics-sink` key `password`,
    `analytics-cdc-<service>` key `password`), and that a key never sits in a rendered config;
  - `slot.failover=true` on CloudNativePG or managed Postgres (A§5.1).

**Interfaces:**
- Consumes: the Task 4 jar and the Task 5 output.
- Produces:
  - the image `elioo-kafka-connect:local` (env `CONNECT_IMAGE`);
  - the compose service `kafka-connect` on 8083;
  - `register-connectors.sh <dir>`;
  - the `KafkaConnect` named `elioo-connect`.

- [ ] **Step 1: Write the failing checks.** Run `bash scripts/check-skill.sh platform` after adding
  only the `check_platform_kafka` changes. Expected: `FAIL … missing platform/kafka/connect/Dockerfile`.
- [ ] **Step 2:** Create the files above.
- [ ] **Step 3:** Run:
  - `bash scripts/check-skill.sh platform`. Expected: `ok platform`.
  - `bash S/platform/kafka/check-manifests.sh`. Expected: the rendered counts include
    `KafkaConnect`; kubeconform passes (or prints `skipped: …`).
- [ ] **Step 4:** Run `bash scripts/build-connect-image.sh --image elioo-kafka-connect:local`, then:
  ```bash
  docker run --rm --entrypoint sh elioo-kafka-connect:local -c 'ls /opt/kafka/plugins; java -version 2>&1 | head -1; command -v curl'
  ```
  Expected: the folders `debezium-connector-postgres`, `debezium-connector-jdbc` and
  `elioo-analytics-smt`; a Java runtime of 17 or later (record it in P52); a curl path. Also run
  `tar tzf` on the JDBC tarball, piped to `grep -c 'postgresql-.*\.jar'`. Expected: ≥ 1 (the JDBC
  sink ships the Postgres driver; if not, add the driver jar at the version Boot 4.1.3 manages).
- [ ] **Step 5:** Commit `feat(platform): Kafka Connect with Debezium 3.7.1 and the analytics SMTs (P52)`.

### Task 7: `platform/analytics/`: database, runbook, alerts, and the pipeline proof

**Files:**
- Create `S/platform/analytics/compose.yml`, `include`d by the pipeline test and extended by the
  demos:
  - `analytics-postgres` (`postgres:17-alpine`, database `analytics`, owner login `elioo` locally);
  - the init script `compose/init-analytics.sql`, which creates `migrator_analytics` (LOGIN),
    `raw_owner` (NOLOGIN), `sink_analytics` (LOGIN, `IN ROLE raw_owner`) and `app_analytics`
    (LOGIN). Passwords are local only and equal to the login names;
    `GRANT raw_owner TO migrator_analytics`;
  - port `127.0.0.1:${ANALYTICS_POSTGRES_PORT:-5437}:5432`.
- Create `S/platform/analytics/compose/secrets/` holding `system.properties`
  (`hmac.key=<local base64 key>`, marked local only) and `sink.properties`. Per-service
  `<service>.properties` files are written by the demos.
- Create `S/platform/analytics/pull-allowlist.sh <source allowlist> <analytics resources dir> <service>`.
  It copies the file to `analytics/allowlists/<service>.v<version>.yaml` (version read with
  `python3 -I`) and prints the `sources.yaml` lines to add.
- Create `S/platform/analytics/k8s/`:
  - `analytics-cluster.yaml`: a CloudNativePG `Cluster` named `analytics`.
  - `source-database-settings.yaml`: an example `Cluster` fragment for a service database, with
    `postgresql.parameters`:
    - `wal_level: logical`, `max_slot_wal_keep_size: 8GB`;
    - `sync_replication_slots: "on"`, `hot_standby_feedback: "on"`.
  - `prometheus-rules.yaml`: a `PrometheusRule` with exactly these alerts:
    - `AnalyticsConnectorNotRunning`: connector or task state ≠ running for 5 m;
    - `AnalyticsSlotWalRetained`: `pg_replication_slots_pg_wal_lsn_diff{slot_name=~"analytics_.*"}
      > 2147483648` for 10 m;
    - `AnalyticsSinkLag`: Kafka Exporter lag of group `connect-analytics-sink-.*` > 10000 for 10 m;
    - `AnalyticsRawStale`: `elioo_analytics_raw_lag_seconds > 120` for 5 m;
    - `AnalyticsReportRefreshFailing`: `increase(elioo_analytics_report_refresh_failures_total[10m]) > 0`.
  - `connectors/`: the strimzi render of the demo allowlist, for reference.
- Create `S/platform/analytics/README.md` (what runs where, deploy order A§6a) and `GO-LIVE.md`
  with the runbook sections A§5.6 lists:
  - restart a failed connector;
  - re-snapshot a table (a signal on `cdc.signal.<service>` with `execute-snapshot`, and the
    `kafka-console-producer` line);
  - drop and re-create a slot;
  - rebuild `raw`: truncate the affected raw tables first, then delete the connector offsets or
    the slot, so `when_needed` re-snapshots;
  - add a table: allowlist, lock, migrator, render, register, signal;
  - rotate the HMAC key: it changes every hash, so it is a rebuild.
- Create `S/platform/analytics/tests/pipeline.sh [--tenancy]`, plus its compose overlay
  `tests/pipeline-compose.yml`. It runs:
  - a source `postgres:17-alpine` with `wal_level=logical` and `max_slot_wal_keep_size=1GB`, with a
    SQL fixture standing in for a migrated service:
    - schema `appointment` (or `t_acme`, `t_north_east`), with the demo's appointment and doctor
      tables;
    - `platform.cdc_heartbeat`;
    - the publication and `cdc_appointment` created by a small `psql` script equivalent to
      `CdcPublication` (the Java step is proven in Task 3; here the pipeline is under test);
  - Kafka with the topics, `kafka-connect`, `analytics-postgres`;
  - the raw DDL from Task 8's template, rendered with the demo values.

  It renders with `render-connector.sh`, registers the connectors, and checks the steps below. It
  removes the stack and volumes on exit, and checks for 5 GB free first. Compose project
  `elioo-analytics-pipeline`.

**Interfaces:**
- Consumes: Tasks 4–6 and Task 8's raw DDL (so this task's Step 3 runs after Task 8; write Steps
  1–2 now and finish after Task 8).
- Produces: the compose services `analytics-postgres`, the four role names, `pull-allowlist.sh`,
  and the runbook section names Task 11 links.

- [ ] **Step 1: Write the failing checks** in `pipeline.sh`. Each prints `ok <name>`:
  ```
  snapshotReadsOnlyAllowlistedColumns   rows existing before the connector start arrive; the start log has no "permission denied"
  insertArrivesWithin60s                INSERT appointment → raw.appointment_appointment row within 60 s
  unlistedColumnNeverLeaves             raw.appointment_appointment has no column "reason"; no topic message contains the reason text
  patientIdIsHashed                     raw patient_id == HMAC vector computed with the local key (python3 hmac), != the source id
  updateArrives                         status change visible
  softDeleteKeepsRow                    UPDATE deleted_at → row kept with deleted_at set
  hardDeleteKeepsStoredValues           DELETE → __deleted = true and doctor_id, starts_at unchanged (R1)
  heartbeatFlows                        raw.appointment_cdc_heartbeat.beat_at within 90 s of now
  addedSourceColumnBecomesNullableRawColumn   ALTER TABLE ADD COLUMN + add to publication → raw column appears (schema.evolution=basic)
  sinkCannotCreateTables                a topic for an unknown table → sink task FAILED with "permission denied for schema raw"; restart after cleanup
  incrementalSnapshotViaKafkaSignal     add doctor table to publication/connector, send execute-snapshot on cdc.signal.appointment → existing doctor rows arrive (R3)
  slotCapIsSet                          SHOW max_slot_wal_keep_size = 1GB
  # --tenancy only
  tenantIdOnKeyAndValue                 rows from t_acme and t_north_east land with tenant_id acme / north-east in one raw table
  tenantHashesDiffer                    the same patient id in both tenants hashes differently
  ```
- [ ] **Step 2:** Run `bash S/platform/analytics/tests/pipeline.sh`. Expected: FAIL (no stack yet).
- [ ] **Step 3:** After Task 8, implement the stack and fixture. Run `pipeline.sh`, then
  `pipeline.sh --tenancy`. Expected: 12 and 14 `ok` lines.
  - If `incrementalSnapshotViaKafkaSignal` fails because Debezium needs a signal table, apply R3's
    fallback: `platform.cdc_signal (id varchar(42) primary key, type varchar(32), data text)`,
    created and published by `CdcPublication`, `signal.data.collection=<db>.platform.cdc_signal`,
    and a Task 3 test `signalTableIsPublished`. Record it in P52.
  - If `hardDeleteKeepsStoredValues` fails because the sink rewrites every column, record it in
    P52 as an accepted limitation: hard deletes keep only the key. Remove the check, and keep
    `KeepStoredValues` for TOAST.
- [ ] **Step 4:** Free the disk. Run `docker image rm elioo-kafka-connect:local` only if the next
  task does not need it, then `docker volume prune -f --filter label=com.docker.compose.project=elioo-analytics-pipeline`
  and `docker builder prune -f`. Check that `df` shows ≥ 5 GB.
- [ ] **Step 5:** Commit `feat(platform): analytics database, runbook, alerts and the pipeline proof (P52)`.

### Task 8: The `analytics` service kind: common templates, `raw`/`report` and `sources.yaml`

**Files** (all under `S/templates/common/analytics/`; destinations per `templates/README.md`'s rules,
with the `analytics/` prefix stripped):
- `resources/analytics/sources.yaml`:
  ```yaml
  sources:
    {{source_service}}:
      context: {{source_context}}
      accepts: [1]
      copy: analytics/allowlists/{{source_service}}.v1.yaml
      published: ""        # path to the source's published allowlist when the build can reach it
  reports:
    appointments-per-doctor-day:
      reads: [{{source_service}}.appointment.doctor_id, {{source_service}}.appointment.starts_at,
              {{source_service}}.appointment.status, {{source_service}}.appointment.deleted_at]
      sensitive: false
  ```
- `resources/analytics/allowlists/{{source_service}}.v1.yaml`: the copy (the demo allowlist of
  Task 5's fixture).
- `resources/db/changelog/analytics-include.yaml`, appended after the kit's includes. It lists, in
  order:
  - `analytics/create-raw-and-report-schemas.sql`: the schemas, owned by `migrator_analytics`;
    `GRANT USAGE ON SCHEMA raw TO raw_owner, sink_analytics, app_analytics`; `report` to
    `app_analytics`; and the function `raw.touch_ingested_at()`, which sets
    `NEW.__ingested_at = clock_timestamp()`;
  - `analytics/create-raw-{{source_context}}-appointment-table.sql`;
  - `analytics/create-raw-{{source_context}}-cdc-heartbeat-table.sql`;
  - `analytics/create-report-appointments-per-doctor-day-tables.sql`;
  - `analytics/enable-row-level-security.sql` (`context:tenancy`).

  A raw table:
  - has the allowlisted columns with deliberate types (hashed → `character(64)`);
  - has `__op character(1)`, `__source_ts_ms bigint`, `__deleted boolean NOT NULL DEFAULT false`
    and `__ingested_at timestamp with time zone NOT NULL DEFAULT clock_timestamp()`;
  - has the trigger, the primary key `(id)`, an index on `(__ingested_at)` and the §10 comments;
  - ends with `ALTER TABLE … OWNER TO raw_owner`, `GRANT SELECT, DELETE … TO app_analytics`,
    `GRANT SELECT, INSERT, UPDATE … TO sink_analytics`.

  The tenancy changesets:
  - add `tenant_id character varying(32) NOT NULL` and make the primary key `(tenant_id, id)`;
  - `ENABLE` and `FORCE ROW LEVEL SECURITY` on every raw and report table;
  - create policies `app_reads` (`TO app_analytics`, R11's `USING`/`WITH CHECK`) and `sink_writes`
    (`TO sink_analytics USING (true) WITH CHECK (true)`).

  Report tables:
  - `report.appointments_per_doctor_day ([tenant_id,] day date, doctor_id uuid, appointments
    integer NOT NULL, refreshed_at timestamptz NOT NULL, PRIMARY KEY ([tenant_id,] day,
    doctor_id))`;
  - `report.appointments_per_doctor_day_src ([tenant_id,] id uuid, doctor_id uuid, day date,
    PRIMARY KEY ([tenant_id,] id))`;
  - `report.refresh_state (report text PRIMARY KEY, watermark timestamptz NOT NULL)`.
- `resources/analytics.properties`:
  - `elioo.analytics.refresh-interval=${ANALYTICS_REFRESH_INTERVAL:PT1M}`;
  - `spring.liquibase.contexts=${ANALYTICS_MODE:single}`;
  - `elioo.security.roles=analytics-viewer,analytics-admin`.
- `test/analytics/SourcesTest.java`: the tests in Step 1, reading `sources.yaml` and the copies
  with SnakeYAML.
- `main/domain/AppointmentsPerDoctorDay.java`:
  `record AppointmentsPerDoctorDay(String tenantId, LocalDate day, UUID doctorId, int appointments)`.
  `tenantId` is null without tenancy.
- `main/domain/ReportRange.java`: `static ReportRange of(LocalDate from, LocalDate to)`. It throws
  `AppException(FIELD_INVALID)` when either is missing, `from > to`, or the span is more than 366
  days.
- `main/application/port/in/dto/response/AppointmentsPerDoctorDayResponseDto.java`:
  `record (LocalDate day, UUID doctorId, int appointments, String tenantId)`. `tenantId` is
  serialized only on the admin route with tenancy (`@JsonInclude(NON_NULL)`).
- `test/domain/ReportRangeTest.java`.
- `integrationTest/AnalyticsSchemaIntegrationTest.java` (common, plain JDBC on its own
  `postgres:17-alpine`):
  - it runs `platform/analytics/compose/init-analytics.sql`, kept as a copy in
    `test-resources/analytics/init-analytics.sql`; `check-skill.sh` compares the two;
  - it runs Liquibase as `migrator_analytics`.

Placeholders added to `templates/README.md` and `tests/sample/analytics/service.env`:
- `{{source_service}}` (`appointment`) and `{{source_context}}` (`appointment`);
- the service renders with `service=analytics`, `schema=analytics`, `root=com.elioo.analytics`,
  `rootPath=com/elioo/analytics`, `feature=appointmentsperdoctorday`.

`scripts/build-sample.sh` gains the mode `--analytics-service` (with `--stack` and plan 1's
`--tenancy`). It renders:
- the kit;
- with `--tenancy`, the messaging layer (the tenant-removed listener consumes Kafka) and the tenancy layer
  through plan 1's `lay_tenancy_layer <svc> <stack> rls` (no `REMOVES`, no `REPLACES`,
  `elioo.tenancy.isolation=rls`);
- `templates/{common,<stack>}/analytics/` with the values overlaid by `service.env`.

It renders no plain slice and no fixtures. It appends `analytics-include.yaml` and imports
`analytics.properties`. Log suffix `analytics-service`.

**Interfaces:**
- Consumes: the role names (Task 7) and the allowlist format (Task 2).
- Produces:
  - the table and column names above, and `report.refresh_state`;
  - the response DTO and `ReportRange`, both used by Tasks 9 and 10;
  - `--analytics-service`.

- [ ] **Step 1: Write the failing tests.**
  ```java
  // SourcesTest
  @Test void everyCopyVersionIsAccepted()            // copy v1, accepts [2] → "appointment v1 is not accepted"
  @Test void copyMatchesThePublishedAllowlist()      // published set and differing → "stale copy: run platform/analytics/pull-allowlist.sh"
  @Test void reportReadsOnlyAcceptedColumns()        // reads appointment.appointment.reason → "not in the copy"
  @Test void identifyingReadsAreSensitive()          // a read column under reason-identifying with sensitive: false → fails
  // AnalyticsSchemaIntegrationTest
  @Test void rawCoversEveryCopiedColumn()            // information_schema columns ⊇ copy columns + __op, __source_ts_ms, __deleted, __ingested_at
  @Test void appLoginOwnsNothing()                   // no table in raw/report with tableowner = app_analytics
  @Test void sinkCannotCreateInRaw()                 // as sink_analytics: CREATE TABLE raw.x → permission denied
  @Test void sinkCanAddAColumn()                     // as sink_analytics: ALTER TABLE raw.appointment_appointment ADD COLUMN extra text → ok
  @Test void ingestedAtIsSetOnUpdate()
  @Test void everyTableHasForcedRowLevelSecurity()   // tenancy: relrowsecurity and relforcerowsecurity for every raw/report table
  @Test void dashedSlugViewerSeesOwnRows()           // tenancy: SET app.tenant='north-east' as app_analytics sees only north-east rows
  @Test void starSeesAllTenants()
  // ReportRangeTest: fromAfterToIsRefused, spanOf367DaysIsRefused, sameDayIsAllowed
  ```
- [ ] **Step 2:** Run `bash scripts/build-sample.sh --analytics-service`. Expected: FAIL (no mode),
  then, after the mode, a build failure in the missing classes.
- [ ] **Step 3:** Write the templates, `service.env` and the harness mode.
- [ ] **Step 4:** Run `bash scripts/build-sample.sh --analytics-service` and the same with
  `--tenancy`. The common files compile only with a stack's files, so Task 9 completes this run.
  Until then, expected: the common tests pass and the build fails only on the missing stack
  classes Task 9 adds.
- [ ] **Step 5:** Commit `feat(templates): analytics service kind — raw, report, sources.yaml (P52)`.

### Task 9: The `analytics` service kind on the reactive stack

**Files** (under `S/templates/reactive/analytics/`):
- `main/application/port/in/AppointmentsPerDoctorDayUseCase.java`:
  ```java
  Mono<List<AppointmentsPerDoctorDayResponseDto>> forViewer(Caller caller, ReportRange range, UUID doctorId);   // doctorId nullable
  Mono<List<AppointmentsPerDoctorDayResponseDto>> forAdmin(Caller caller, ReportRange range, UUID doctorId, String tenantId);  // tenantId nullable = all
  ```
- `main/application/port/in/RefreshReportUseCase.java`: `Mono<Integer> refresh()`, which returns the
  rows changed.
- `main/application/port/out/AppointmentsPerDoctorDayPersistencePort.java`:
  ```java
  Flux<AppointmentsPerDoctorDay> find(String tenantScope, ReportRange range, UUID doctorId);  // tenantScope: slug, "*", or null without tenancy
  Mono<Integer> refreshIncrementally(Instant now);
  ```
- `main/application/service/AppointmentsPerDoctorDayService.java`.
  - Without tenancy, the scope is `null`.
  - With tenancy, a viewer's scope is `caller.tenantId()`. A viewer without one is
    `AppException(AUTH_FORBIDDEN)`, and the service logs WARN.
  - An admin's scope is `tenantId` or `"*"`.
  - Results are ordered by `day, doctorId`.
- `main/application/service/RefreshReportService.java`. It times `elioo.analytics.report.refresh.duration`
  and counts `elioo.analytics.report.refresh.failures`, both tagged
  `report=appointments-per-doctor-day`. A failure keeps the last good table: the transaction rolls
  back.
- `main/adapter/in/controller/AppointmentsPerDoctorDayController.java`:
  `@RequestMapping("/api/v1/analytics")`, with `GET /analytics-viewer/appointments-per-doctor-day`
  and `GET /analytics-admin/appointments-per-doctor-day`. Parameters `from`, `to` (ISO dates),
  optional `doctorId`, and on admin only `tenantId`. Responses: `ApiResponse` with
  `PaginationMeta.single(n)`.
- `main/adapter/in/schedule/ReportRefreshJob.java`:
  `@Scheduled(fixedDelayString = "${elioo.analytics.refresh-interval}")`. It calls
  `refresh().block()` on a bounded-elastic scheduler thread. Add a Checkstyle `blockCall`
  suppression for `adapter[\\/]in[\\/]schedule[\\/][A-Za-z0-9]+Job\.java$`, as messaging did for
  listeners.
- `main/adapter/out/persistence/AppointmentsPerDoctorDayPersistenceAdapter.java`, and
  `…/repository/AppointmentsPerDoctorDayR2dbcRepository.java` with `…Impl`.
  - Every read and the refresh run in a transaction whose first statement (tenancy on) is
    `SELECT set_config('app.tenant', $1, true)`.
  - A connection-acquire failure maps to `AppException(DOWNSTREAM_UNAVAILABLE)` (R14).
  - The refresh SQL is one transaction:
    1. `SELECT pg_try_advisory_xact_lock(hashtext('report.appointments_per_doctor_day'))`; when
       false, return 0.
    2. `w := watermark − interval '2 minutes'`.
    3. Changed rows `c` := raw rows with `__ingested_at > w`.
    4. Affected pairs := old pairs from `_src` for `c.id` ∪ new pairs from `c` that count (live,
       `NOT __deleted`, `deleted_at IS NULL`, status not in `CANCELLED`, `DECLINED`).
    5. Upsert `_src` for counting rows; delete `_src` for non-counting ones.
    6. Recompute `appointments` for affected pairs from `_src`: upsert, then delete pairs with 0.
    7. `watermark := max(__ingested_at of c)`, or keep it.
- `main/adapter/out/persistence/RawLagGauge.java`. It registers `elioo.analytics.raw.lag` (seconds,
  tags `source`, `database`), read every 30 s from `raw.<context>_cdc_heartbeat`.
- `main/adapter/in/messaging/TenantRemovedListener.java`: tenancy only;
  `@ConditionalOnProperty("elioo.tenancy.enabled")`.
  - It listens on `platform.tenant.v1` with group `analytics-tenant-removal`.
  - On `status == "removed"` it calls `RemoveTenantDataUseCase.remove(slug)`: in one transaction,
    with `app.tenant = slug`, delete from every `raw`/`report` table that has `tenant_id` (listed
    from `information_schema.columns`). Idempotent.
  - Add the stack's `RemoveTenantDataUseCase`/`Service`/port to the same file set.
- Tests:
  - `test/application/service/AppointmentsPerDoctorDayServiceTest.java`;
  - `test/adapter/in/controller/AppointmentsPerDoctorDayControllerTest.java`;
  - `integrationTest/AppointmentsPerDoctorDayRefreshIntegrationTest.java`;
  - `integrationTest/AppointmentsPerDoctorDayApiIntegrationTest.java`;
  - `integrationTest/AnalyticsRowLevelSecurityIntegrationTest.java` (tenancy only);
  - `integrationTest/TenantRemovedIntegrationTest.java` (tenancy only).

  The integration tests connect the app as `app_analytics`, never as the superuser, and write raw
  rows as `sink_analytics` would.

**Interfaces:**
- Consumes: Task 8's DTO, domain, `ReportRange` and tables; `Caller.tenantId()` (contract); plan
  1's `elioo.tenancy.isolation=rls` (plan 1 Task 16); the kit's `AppException`, `ApiResponse` and
  `PaginationMeta`.
- Produces: the endpoint paths and metrics, used by Tasks 12–13.

- [ ] **Step 1: Write the failing tests.**
  ```java
  // RefreshIntegrationTest
  @Test void bookingCountsOnItsDay()                 // raw insert (CONFIRMED, starts 2026-12-10T09:00Z) → (2026-12-10, doctor) = 1
  @Test void rescheduleMovesTheCount()               // update starts_at to 2026-12-11 → 12-10 row gone, 12-11 = 1
  @Test void cancelRemovesTheCount()                 // status CANCELLED → pair deleted
  @Test void hardDeleteRemovesTheCount()             // __deleted = true
  @Test void lateIngestedRowWithinOverlapIsCounted() // __ingested_at = watermark − 90 s → counted
  @Test void secondRefreshIsIdempotent()             // returns 0 changes, same table
  @Test void concurrentRefreshRunsOnce()             // two in parallel: one returns 0
  @Test void failedRefreshKeepsLastGoodTable()       // forced error mid-run → table unchanged, failures counter = 1
  // ApiIntegrationTest
  @Test void viewerReadsTheReport()                  // 200, data[0].appointments = 1, no tenantId field
  @Test void patientRoleIsForbidden()                // 403 AUTH_FORBIDDEN
  @Test void fromAfterToIs400()                      // FIELD_INVALID
  @Test void analyticsDatabaseDownAnswers503()       // container paused → 503 DOWNSTREAM_UNAVAILABLE
  // RowLevelSecurityIntegrationTest (tenancy)
  @Test void viewerOfTenantAGetsNoRowOfTenantB()     // every report endpoint, B's rows seeded, A's viewer: no tenant B day/doctor present
  @Test void viewerWithoutTenantIsForbidden()
  @Test void adminSeesAllTenantsWithTenantIds()
  @Test void adminCanFilterOneTenant()
  // TenantRemovedIntegrationTest (tenancy)
  @Test void removedTenantRowsAreDeleted()           // raw and report rows of B gone, A's untouched
  @Test void suspendedTenantRowsStay()
  @Test void removedTwiceIsHarmless()
  ```
  The service and controller unit tests mirror the routes: scope selection per role, and the
  query-parameter binding.
- [ ] **Step 2:** Run `bash scripts/build-sample.sh --analytics-service`. Expected: FAIL (classes
  missing).
- [ ] **Step 3:** Implement the files.
- [ ] **Step 4:** Run `bash scripts/build-sample.sh --analytics-service` and the same with
  `--tenancy`. Expected: `ok   sample analytics-service` and `…+tenancy`, with Checkstyle and
  ArchUnit green. Run `bash scripts/build-sample.sh`. Expected: unchanged.
- [ ] **Step 5:** Commit `feat(templates): analytics service kind on the reactive stack (P52)`.

### Task 10: The `analytics` service kind on the servlet stack

**Files:** `S/templates/servlet/analytics/`, holding the same files as Task 9, with the servlet
stack's forms (templates/README "Per stack"):
- the use case returns `List<AppointmentsPerDoctorDayResponseDto>` and `int refresh()`;
- `…JdbcRepository` with `…Impl` on `JdbcClient`;
- the tenant scope set with `SELECT set_config('app.tenant', ?, true)` in a `@Transactional`
  method;
- `ReportRefreshJob` calls `refresh()` directly: no `block()`, no suppression;
- `RestTestClient`, `JdbcClient` and AssertJ in the integration tests.

**Interfaces:** the same as Task 9 (stack forms), and the same test names.

- [ ] **Step 1:** Write the same tests as Task 9 in the servlet stack's forms.
- [ ] **Step 2:** Run `bash scripts/build-sample.sh --stack servlet --analytics-service`.
  Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run it, then with `--tenancy`. Expected: `ok` twice. Run
  `bash scripts/build-sample.sh --stack servlet`. Expected: unchanged.
- [ ] **Step 5:** Commit `feat(templates): analytics service kind on the servlet stack (P52)`.

### Task 11: Guide §19, §9/§10/§16, RULES, SKILL.md, READMEs and checks

**Files:**
- Create `S/guide/19-analytics.md` (`## 19. Analytics`), with these sections:
  - **When to use it**: business figures across services, a little behind real time; never a
    service's own read path.
  - **The allowlist**: the format, default nothing, the identifying list, hashing, the lock and the
    version rule (R9), the published file.
  - **The source database**: `wal_level=logical`, the publication with column lists, replica
    identity `DEFAULT` (R1), the CDC login, the heartbeat, `max_slot_wal_keep_size`, and
    `ANALYTICS_ENABLED`/`ANALYTICS_CDC_PASSWORD`.
  - **The pipeline**: the connectors, topics, SMT chain, sink, and `render-connector.sh`.
  - **With tenancy**: the include regex, `TenantId`, per-tenant keys, `ALTER PUBLICATION … ADD
    TABLE` in watch mode, own-database connectors (R8).
  - **The analytics service**: the kind, `sources.yaml`, `raw`/`report`, the refresh (R12), the
    routes (R13), the roles, RLS (R11), tenant removal (R19), sensitive reports audited (P46), and
    503 (R14).
  - **Deploy order** (A§6a).
  - **Operations**: the metrics, the alerts, and the runbook link to
    `platform/analytics/GO-LIVE.md`.
  - **Tests.**
  - **Rules**, exactly these badged lines:
    - `**Enforced (kit)** Only allowlisted tables and columns leave a service; each exists in the changelogs, the primary key is listed, and infrastructure, ref and platform tables never are (`AnalyticsAllowlistTest`). (accepted: P52)`
    - `**Enforced (kit)** An identifying column leaves only hashed or with a written `reason-identifying` (`identifyingColumnsNeedAReason`).`
    - `**Enforced (kit)** Renaming, dropping or un-hashing an allowlisted column raises the allowlist version in the same change (`renamedOrDroppedColumnNeedsVersionBump`, `unhashingAColumnNeedsAVersionBump`).`
    - `**Enforced (kit)** The migrator keeps the publication `analytics_<service>` equal to the allowlist, with column lists; nobody edits it by hand.`
    - `**Convention** Connector configs come only from `render-connector.sh`; no key or password in a rendered config.`
    - `**Enforced** The analytics service accepts each source version it reads and its raw tables cover every copied column (`SourcesTest`, `rawCoversEveryCopiedColumn`).`
    - `**Enforced** [tenancy] Every raw and report table has forced row-level security and the service's login owns none (`everyTableHasForcedRowLevelSecurity`, `appLoginOwnsNothing`).`
    - `**Convention** Reports return aggregates or hashed ids; a report reading an identifying column is `sensitive` and audits each read (P46).`
- Modify the guides:
  - `S/guide/09-persistence.md`: the analytics database is read through RLS scope, not a tenant
    transaction (pointer to §19).
  - `S/guide/10-liquibase.md`: `platform/create-cdc-heartbeat-table.sql`; the migrate run mode's
    publication step; `wal_level=logical` in the database settings; contexts `single`/`tenancy` in
    the analytics service.
  - `S/guide/16-messaging.md` "Running Kafka": Connect, the `connect.*` and `cdc.*` topics, and that
    services never produce to `cdc.*`.
- Run `python3 scripts/rules-index.py > S/RULES.md`.
- Modify `S/SKILL.md`: the `analytics` service kind and §19 in the section list.
- Modify `S/templates/README.md`: an "Analytics" section, with the table of files and the
  `--analytics-service` proof.
- Modify `S/kit/README.md`: the `analytics/` layer and `--analytics`.
- Modify `scripts/check-skill.sh`. Add `check_platform_analytics`, called from `check_platform`:
  - the files of Tasks 4–7 exist, and `bash -n` passes on every `*.sh`;
  - `render-test.sh` passes when `python3` with PyYAML exists, else `skipped: …`;
  - the demos' committed connector files equal a fresh render (Task 12);
  - `test-resources/analytics/init-analytics.sql` equals `platform/analytics/compose/init-analytics.sql`;
  - `prometheus-rules.yaml` names the five alerts;
  - `kit/common/analytics/identifying-columns.txt` contains `full_name`, `email`, `phone`,
    `mobile`, `address`, `notes` and `date_of_birth`.

**Interfaces:**
- Consumes: every earlier task's names.
- Produces: §19's section anchors, linked from the platform READMEs.

- [ ] **Step 1:** Run `bash scripts/check-skill.sh guide platform` with only the
  `check_platform_analytics` change. Expected: FAIL naming the missing guide or demo files.
- [ ] **Step 2:** Write the guide sections and READMEs, then regenerate `RULES.md`.
- [ ] **Step 3:** Run `bash scripts/check-skill.sh all`. Expected: every part `ok` (the demo
  connector comparison is completed by Task 12; until then it prints `skipped: no demo connectors yet`).
- [ ] **Step 4:** Commit `docs(skill): guide §19 analytics, §9/§10/§16, rules and checks (P52)`.

### Task 12: Both demos gain the pipeline and an analytics service

**Files** (for `demo/` (reactive) and `demo-servlet/` (servlet); each line holds for both):
- The `appointment` service:
  - `<demo>/services/appointment/src/main/resources/analytics/allowlist.yaml`. The demo allowlist:
    - `version: 1`;
    - `appointment`: `[id, doctor_id, patient_id, starts_at, status, created_at, updated_at,
      deleted_at]`, `hash: [patient_id]`;
    - `doctor`: `[id, specialty, created_at, updated_at, deleted_at]`, `reason-identifying: {}`.
  - Its `allowlist.lock`.
  - Copies of the kit's `analytics/` layer files, `analytics.gradle` applied, and the heartbeat
    changelog in the platform master.
- `<demo>/services/analytics/`: rendered from the kit and Task 8/9 (reactive) or Task 8/10
  (servlet) with `tests/sample/analytics/service.env`, and with `published:
  ../appointment/src/main/resources/analytics/allowlist.yaml` in `sources.yaml`. Its
  `settings.gradle` entry.
- `<demo>/analytics/connectors/`: the output of
  `render-connector.sh services/appointment/src/main/resources/analytics/allowlist.yaml appointment appointment`,
  committed. With tenancy, `<demo>/analytics/connectors-tenancy/`: `--tenancy` plus
  `--database $TENANT_OWN_DB_ALIAS`.
- `<demo>/analytics/secrets/appointment.properties`: `cdc.password=local-only-cdc-password`.
- `<demo>/kafka/topics/`: copies of the new topic manifests (`cdc.appointment.appointment`,
  `cdc.appointment.doctor`, `cdc.appointment.cdc_heartbeat`, `cdc.signal.appointment`,
  `cdc.heartbeat.appointment`, `connect.*`). The new topic files also go into
  `S/platform/kafka/strimzi/topics/` and both kustomizations, with `# EXAMPLE ONLY` headers as
  today's examples have. `check_platform_kafka`'s copy list includes them.
- Modify `<demo>/docker-compose.yml`:
  - `postgres` gains the Task 3 `command`.
  - `appointment-migrate`: the appointment image with `--elioo.migrate=deploy`,
    `ANALYTICS_ENABLED: "true"` and `ANALYTICS_CDC_PASSWORD: local-only-cdc-password`, and
    `restart: "no"`. `appointment` depends on it (`service_completed_successfully`). The plain
    `docker-compose.yml` has no migrator before this task (plan 3's are in the tenancy overlay only).
  - `kafka-connect` is extended from `platform/kafka/compose.yml`. Its secrets volume mounts
    `./analytics/secrets` and `../skills/elioo-java-style/platform/analytics/compose/secrets`,
    merged into `/opt/kafka/external-configuration/analytics`.
  - `connect-register`: the Connect image running `register-connectors.sh /connectors`
    (`./analytics/connectors:/connectors:ro`), `restart: "no"`, depending on `kafka-connect`
    healthy, `appointment-migrate` completed and `analytics-migrate` completed.
  - `analytics-postgres` is extended from `platform/analytics/compose.yml`.
  - `analytics-migrate`: the analytics image with `--elioo.migrate=deploy` as `migrator_analytics`.
  - `analytics`: the image `${ANALYTICS_IMAGE:-analytics:local}`, with:
    - `<<: *service-environment` for the issuer, audience and roles claim;
    - its DB URLs, user `app_analytics`;
    - `FLAGS_ENABLED: "false"` and `MESSAGING_ENABLED: "false"` (single tenant).
- Modify `<demo>/docker-compose.ports.yml`: `analytics` on `127.0.0.1:${ANALYTICS_PORT:-58183}:8080`.
- Modify `<demo>/gateway/application-demo.yml`: `analytics: uri: http://analytics:8080`.
- Modify `S/platform/keycloak/demo.env`: `ROLES=patient,doctor,admin,analytics-viewer,analytics-admin`.
  Modify `<demo>/keycloak/seed.sh`: `user viewer1 analytics-viewer Viewer` and
  `user analyst1 analytics-admin Analyst`.
- The tenancy demo (`$TENANCY_DEMO` from `tests/analytics/tenancy.env`):
  - plan 3's tenancy compose overlay gains the same services, with `ANALYTICS_MODE: tenancy`, the
    `connectors-tenancy/` mount, and the own-database Postgres's `command`;
  - in the overlay, `appointment-migrate` is plan 3's watch migrator, which never exits: add the two
    analytics variables to it, and make `connect-register` depend on it `service_healthy` (plan 1's ready
    file) instead of `service_completed_successfully`;
  - the analytics service gets `ELIOO_TENANCY_ENABLED: "true"`, `ELIOO_TENANCY_ISOLATION: rls`
    and `MESSAGING_ENABLED: "true"`;
  - per-tenant users `viewer-<TENANT_A>` (realm `t-acme`) and `viewer-<TENANT_B>` (realm `demo`, member of
    organization `beta`), role `analytics-viewer`, are added through plan 3's `tenancy/seed-tenants.sh`;
    `tenancy/overlay.env` (the registry's overlay env) gains `analytics-viewer` in `ROLES`, so every tenant
    realm carries the role;
  - `analyst1` lives in realm `demo`, beside plan 3's `platform-admin1`;
  - the admin route `/api/v1/analytics/analytics-admin/**` is declared a platform route
    (`elioo.tenancy.platform-routes`) in the analytics service, and the demo's
    `gateway/application-tenancy.yml` gains, first in the list, plan 3's platform group
    `{ name: platform, platform: true, hosts: ["app.localhost"], paths: ["/api/*/analytics/analytics-admin/**"] }`.
- Modify `scripts/build-demo-images.sh`: build `analytics` with the other services
  (`ANALYTICS_IMAGE`), and the Connect image (Task 6).

**Interfaces:**
- Consumes: Tasks 2–10, and plan 3's tenancy overlay and seed.
- Produces:
  - the compose services `appointment-migrate`, `kafka-connect`, `connect-register`,
    `analytics-postgres`, `analytics-migrate` and `analytics`;
  - the users `viewer1`, `analyst1`, `viewer-<TENANT_A>` and `viewer-<TENANT_B>`.

- [ ] **Step 1: Write the failing checks.** Run, in each demo:
  `./gradlew :services:appointment:test --tests '*AnalyticsAllowlistTest'` and
  `./gradlew :services:analytics:build`. Expected: FAIL (nothing there).
- [ ] **Step 2:** Add the files above.
- [ ] **Step 3:** Run `./gradlew build` in `demo/` and in `demo-servlet/`. Expected: BUILD
  SUCCESSFUL, including `AnalyticsAllowlistTest`, `SourcesTest` (whose
  `copyMatchesThePublishedAllowlist` now compares against the real source) and the analytics
  integration tests.
- [ ] **Step 4:** Run `bash scripts/check-skill.sh all`. Expected: `ok` everywhere, including the
  connector re-render comparison and the topic copies.
- [ ] **Step 5:** Commit `feat(demo): analytics pipeline and service in both demos (P52)`.

### Task 13: The analytics smoke, `--demo-analytics`

**Files:**
- Create `tests/analytics/up.sh <demo dir> [--tenancy]`, in the style of `tests/messaging/demo-smoke.sh`:
  - `set -euo pipefail`, and checks for 5 GB free.
  - Compose project `elioo-analytics-smoke`. Images under `:smoke` tags:
    `elioo-analytics-smoke-appointment`, `-analytics`, `-connect`, `-gateway`, `-flags-server`,
    `-keycloak-overlay`.
  - Host ports from the environment, with defaults in 562xx/582xx/592xx, clear of the other smokes.
  - With `--tenancy` it sources `tests/analytics/tenancy.env` and the token library it names, uses
    `$TENANCY_COMPOSE_FILES`, and also builds `elioo-analytics-smoke-tenant-registry` (`TENANT_REGISTRY_IMAGE`,
    plan 2's `--image`), removed on exit with the others.
  - Every API call goes **through the gateway** (`curl --resolve`), with tokens from
    `tests/lib/demo-auth.sh` (or `$TENANT_TOKEN_FN`): single tenant on `app.localhost:$GATEWAY_PORT`; with
    tenancy, a tenant's calls on `$TENANT_A_HOST` or `$TENANT_B_HOST`, and `analyst1` on `app.localhost`.
  - On exit:
    - `compose down -v --remove-orphans`;
    - unless `SMOKE_KEEP_IMAGES=1`, remove the six smoke images above;
    - with `SMOKE_PRUNE_BUILD_CACHE=1`, `docker builder prune -f`.
- Modify `scripts/build-sample.sh`: the mode `--demo-analytics` (with `--stack`, and `--tenancy`
  passed on). It runs `tests/analytics/up.sh` on `demo` or `demo-servlet`, and prints
  `ok   demo-analytics (<stack>[+tenancy])`.

**Interfaces:**
- Consumes: Task 12's services and users, Task 9's routes, and `tests/analytics/tenancy.env`.
- Produces: the smoke the final verification runs.

- [ ] **Step 1: Write the smoke's checks.** Each prints `== <name>` and fails with
  `FAIL: <name>: <detail>`:
  ```
  connectors_running             connect-register completed; GET /connectors/analytics-source-appointment/status → RUNNING (task too)
  booking_reaches_the_report     doctor1 registers, patient1 registers and books on DAY (tomorrow, UTC) through the gateway;
                                 viewer1 GET /api/v1/analytics/analytics-viewer/appointments-per-doctor-day?from=DAY&to=DAY
                                 shows {doctorId, appointments: 1} within 150 s (poll every 5 s; print the seconds taken)
  patient_cannot_read_analytics  patient1 on the same route → 403
  raw_has_no_unlisted_column     psql in analytics-postgres: no column "reason" in raw.appointment_appointment
  patient_id_is_hashed           raw patient_id matches ^[0-9a-f]{64}$ and differs from the booked patient's id
  cancel_leaves_the_report       patient1 cancels; the pair disappears within 150 s
  heartbeat_is_fresh             raw.appointment_cdc_heartbeat beat_at within 90 s
  admin_reads_too                analyst1 on /analytics-admin/… → 200
  # --tenancy
  tenant_rows_are_isolated       a patient of TENANT_A books; viewer-TENANT_A sees 1 within 150 s; viewer-TENANT_B gets data == [] for that DAY
  tenant_b_sees_its_own          a patient of TENANT_B books; viewer-TENANT_B sees 1, viewer-TENANT_A still sees only its own doctor
  admin_sees_both_tenants        analyst1 on the platform route sees both rows with tenantId set
  ```
- [ ] **Step 2:** Run `bash scripts/build-sample.sh --demo-analytics`. Expected: FAIL until the
  script exists, then iterate until it passes on `demo` (reactive, single tenant):
  `ok   demo-analytics (reactive)`.
- [ ] **Step 3:** Prune: `docker image rm` the six `elioo-analytics-smoke-*:smoke` images (the
  script does this) and run `docker builder prune -f`. Check `df` ≥ 5 GB. Then run
  `bash scripts/build-sample.sh --stack servlet --demo-analytics`. Expected:
  `ok   demo-analytics (servlet)`. Prune the same way.
- [ ] **Step 4:** Run `bash scripts/build-sample.sh --stack <TENANCY_DEMO's stack> --demo-analytics --tenancy`.
  Expected: `ok   demo-analytics (<stack>+tenancy)`, with `tenant_rows_are_isolated` printed. Prune
  the same way, and also run `docker volume prune -f --filter label=com.docker.compose.project=elioo-analytics-smoke`.
- [ ] **Step 5:** Commit `test(demo): analytics smoke through the gateway, single tenant and tenancy (P52)`.

### Task 14: Final verification

**Files:** none new. Fix only what a check names.

- [ ] **Step 1:** Run `bash scripts/check-skill.sh all`. Expected: every part `ok`.
- [ ] **Step 2:** Run, one after the other, each with a disk check (≥ 5 GB) between:
  - `bash scripts/build-sample.sh` and `--stack servlet`;
  - `bash scripts/build-sample.sh --analytics` on both stacks;
  - `bash scripts/build-sample.sh --analytics-service` on both stacks, with and without
    `--tenancy`;
  - the four new violation runs (two fixtures × two stacks).

  Expected: every line `ok`, and the existing test counts unchanged for the plain renders.
- [ ] **Step 3:** Run `bash S/platform/analytics/tests/render-test.sh`,
  `bash S/platform/analytics/tests/pipeline.sh --tenancy` and `bash S/platform/kafka/check-manifests.sh`.
  Expected: all `ok`. Prune after the pipeline run (Task 7 Step 4).
- [ ] **Step 4:** Spec walk:
  - every A§5.x bullet and A§6 row is covered by a task or a Ruling. Read P52's `Rulings:` against
    the spec;
  - `bash scripts/check-skill.sh hygiene` is `ok`: its name list covers the new files, so no
    employer, company or client name was written.
- [ ] **Step 5:** Commit any fixes as `fix(skill): P52 final verification`. If there are none, make
  no commit.

---

## Self-review notes (for the reviewer of this plan)

- **Spec coverage.**
  - A§5.1 → Tasks 3, 7, 12, R1–R4, R7, R8, R17.
  - A§5.2 → Tasks 2, 4, 5, R9, R10.
  - A§5.3 → Tasks 4–7, R2, R3, R6.
  - A§5.4 → Tasks 7, 8, R11, R12, R16.
  - A§5.5 → Tasks 8–10, R13, R14, R18, R19.
  - A§5.6 → Tasks 7, 9 (metrics), runbook.
  - A§5.7 → Tasks 1, 6–13.
  - A§6 rows:
    - connector stopped or invalidated: runbook, `when_needed`, alerts;
    - failover: R8 and the GO-LIVE notes;
    - rename: Task 2 and `SourcesTest`;
    - analytics database down: Task 9 `analyticsDatabaseDownAnswers503`;
    - refresh fails: `failedRefreshKeepsLastGoodTable`;
    - identifying column without reason: Task 2.
  - A§6a → Tasks 7, 8, 12 (`pull-allowlist.sh`, `published:`, the committed renders).
- **Names checked against the contract:**
  - `analytics_<service>`, `cdc_<service>`, `platform.cdc_heartbeat`;
  - `raw.<context>_<table>`, `app.tenant`;
  - `com.elioo.analytics.smt.HmacHash`;
  - `render-connector.sh <allowlist> <service> <context> [--tenancy]` (options only added);
  - `analytics/sources.yaml` (under `src/main/resources/`);
  - `analytics-viewer` and `analytics-admin`.

  R8 is the one deviation, and only for a database other than the main one.

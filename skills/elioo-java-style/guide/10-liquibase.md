## 10. Liquibase

Liquibase is the default. A repo that already uses Flyway keeps Flyway (§0).

### Where things go

```
src/main/resources/db/changelog/
├── db.changelog-master.yaml          the ordered list; new work appends one include
├── create-doctor-chamber-table.sql
└── create-vital-sign-table.sql       one new file per change
```

```yaml
databaseChangeLog:
  # existing includes stay exactly as they are
  - include:
      file: db/changelog/create-doctor-chamber-table.sql
  - include:
      file: db/changelog/create-vital-sign-table.sql
```

- One new SQL file per change, named `<verb>-<thing>[-table].sql`
  (`create-vital-sign-table.sql`, `add-unit-to-vital-sign.sql`), appended to
  `db.changelog-master.yaml` as an `include`.
- **Never edit an applied file.** The checksum covers the whole file; an edit fails startup
  everywhere it was applied. A fix is a new file. A file edited after it shipped keeps the
  databases that applied it starting with `--validCheckSum: <its earlier checksum>` under its
  `--changeset` line (`DATABASECHANGELOG.MD5SUM` holds it). `ANY` instead only where the earlier
  checksum is not one value: the SQL holds a changelog parameter (`${runtimeUser}`, filled in before
  the checksum), or it is a kit file whose text the kit renders per service (`{{service}}`); a
  comment says which. A schema change the edit made reaches those databases as a new changeset (F95).
- The app runs the migrations over JDBC at startup (`spring.liquibase.*`); it uses R2DBC
  otherwise. Liquibase's lock table keeps two replicas from migrating at once. When a service
  runs as several replicas on Kubernetes, migrations move to a job before the deploy and the
  app's database user loses DDL rights (decided: D12): that job is the migrate run mode below.

### The migrate run mode

The service's own image applies its changelogs and exits (`core/migrate/`, accepted: P51), with or
without tenancy:

```
java -jar app.jar --elioo.migrate=deploy
```

- It runs as the migrator, a login of its own with the right to change the schema:
  `MIGRATOR_DB_USERNAME` and `MIGRATOR_DB_PASSWORD` (`elioo.migrate.username`, `.password`); without
  them the service's own login migrates. The app's login then needs no DDL right.
- A deployment that migrates this way sets `LIQUIBASE_AT_STARTUP=false`
  (`spring.liquibase.enabled=${LIQUIBASE_AT_STARTUP:true}`), so the app applies nothing at start-up.
- The run switches off the web server, start-up Liquibase, Kafka, flags and audit, and makes beans
  lazy (`MigrateModeEnvironment`); `@NotMigrating` keeps a service's own scheduled job, lifecycle or
  runner out of it: on the class of a scanned `@Component`, or on the `@Bean` method (or configuration
  class) of a bean a method makes, never on that bean's class.
- Without tenancy it applies `db.changelog-master.yaml` (`SingleSchemaMigrationPlan`), only the
  changesets of `spring.liquibase.contexts` when it is set, as start-up Liquibase does, then logs
  `Migrated: database=main, status=succeeded, changesets=<n>, ms=<n>` (INFO), or on a failure
  `Migrated: database=main, status=failed, error=<Class>, ms=<n>` (ERROR, no `changesets`), then the summary. Exit 0; 1 when it failed;
  2 on a usage error (`watch`, which needs tenancy, or an unknown value). `MigrationStep` beans run after
  the changelog, on the migrator's connection (§18).
- With tenancy it is the only way changelogs are applied (§18, Migrations and the migrator).
- A service that publishes to analytics (§19, accepted: P52) has one more step after the changelog,
  `CdcMigrationStep`: it makes the CDC login, its column grants, the heartbeat row and the publication
  `analytics_<service>` equal the allowlist, on a fresh auto-commit connection, and serialises with an
  advisory lock because tenant schemas migrate in parallel (`elioo.migrate.parallelism`). With
  `ANALYTICS_ENABLED` off (the default) it does nothing.

### Under tenancy: the split changelogs

A service that serves tenants (§18) has no master changelog (the layer removes it); its changesets live
in three folders, each with its own changelog file:

```
src/main/resources/db/changelog/
├── tenant/db.changelog-tenant.yaml    every tenant schema, as tenant_owner; the slices' tables
├── ref/db.changelog-ref.yaml          once per database, in ref: reference data every tenant reads
└── platform/db.changelog-platform.yaml once per database, in platform: the kit's outbox and idempotency tables
```

- A `tenant/` changeset names **no schema** (`CREATE TABLE vital_sign`): it runs in each tenant's
  schema through `search_path`. A `ref/` one names `ref.`, a `platform/` one `platform.`.
- New work appends one include at the end of its folder's changelog; the rules above hold in each.
- `TenantChangelogMigrationTest` replaces `LiquibaseMigrationTest`: the tenant changelog applies to two
  tenant schemas (each table granted to its own tenant's roles only), a second run is a no-op, every
  tenant changeset rolls back, and `ref/` and `platform/` apply once per database.
- **Expand, then contract, is binding.** Every tenant schema migrates before the rollout, while the old
  code still runs, so a `tenant/` changeset only adds (a table, a nullable column, an index). A column
  or table is removed in a later release, once no running code reads it. Without tenancy it is the
  same good practice for a migrate run before a rolling deploy.

### With analytics

Two more places carry a changeset (§19, accepted: P52):

- **The heartbeat table.** A service that publishes to analytics includes the kit's
  `platform/create-cdc-heartbeat-table.sql` (`platform.cdc_heartbeat`), after the platform schema exists:
  at the end of its master changelog without tenancy, in `platform/db.changelog-platform.yaml` with it.
  A service without tenancy, or with identity-only tenancy, has no `platform` schema, so it includes the
  kit's `platform/create-platform-schema.sql` first; with schema tenancy it also includes
  `platform/enable-cdc-heartbeat-row-level-security.sql` after the table.
  The table is in the publication, never in the allowlist.
- **The analytics service's own changelog** holds `raw` and `report`. A changeset header with
  `context:single,tenancy` runs always; one for tenancy only (the `tenant_id` column and forced row-level
  security) says `context:tenancy`. A migrate deploy honours `spring.liquibase.contexts`, which the service sets
  from `ANALYTICS_MODE`. A service's database also runs `wal_level=logical` (a setting of the database,
  not a changeset: `platform/analytics/k8s/source-database-settings.yaml`, the kit's compose files).

### The model changeset

Formatted SQL (accepted: P13): every file starts with `--liquibase formatted sql`, has one
`--changeset elioo:<yyyy-mm-dd>-<slug>` and ends with the `--rollback` that undoes it.

- `CREATE TABLE <schema>.<table>`, snake_case, singular. **No `IF NOT EXISTS`** (decided: D12):
  a table that already exists in another shape must fail the changeset, not be recorded as
  applied with the drift hidden. Adopting an existing database is a precondition in one
  changeset, not a habit. The one exception is `CREATE SCHEMA IF NOT EXISTS`: a schema has no
  shape to drift, and whoever provisions the database may create it first.
- `id uuid` primary key: a UUIDv7 the application assigns (§9, decided: D10).
- Foreign keys named `<table>_<column>_fkey`, `uuid` too.
- Audit columns NOT NULL with **no default**: auditing fills them (decided: D11).
- `deleted_at` (NULL = live) and a partial index on live rows: `WHERE deleted_at IS NULL`.
- A `CHECK` constraint for every rule the domain enforces: a rule enforced in code is
  enforced in the database too.
- `COMMENT ON` the table and every column; PHI columns say `PHI.`

```sql
--liquibase formatted sql

--changeset elioo:2026-11-18-create-vital-sign-table
--comment: Vital sign table. One row per reading a patient records. Child of health_record.patient (1:N).
CREATE TABLE health_record.vital_sign (
    id               uuid                   NOT NULL,
    patient_id       uuid                   NOT NULL,
    type             character varying(32)  NOT NULL,
    value            numeric(10, 2)         NOT NULL,
    created_by       character varying(128) NOT NULL,
    created_at       timestamp with time zone NOT NULL,
    updated_by       character varying(128) NOT NULL,
    updated_at       timestamp with time zone NOT NULL,
    deleted_at       timestamp with time zone,
    CONSTRAINT vital_sign_pkey PRIMARY KEY (id),
    CONSTRAINT vital_sign_patient_id_fkey FOREIGN KEY (patient_id)
        REFERENCES health_record.patient (id),
    -- The rule VitalSign.create() applies in code, enforced here too.
    CONSTRAINT vital_sign_value_chk CHECK (value > 0)
);

CREATE INDEX idx_vital_sign_patient_type_created
    ON health_record.vital_sign (patient_id, type, created_at DESC)
    WHERE deleted_at IS NULL;

COMMENT ON TABLE  health_record.vital_sign                 IS 'Vital-sign readings recorded by a patient.';
COMMENT ON COLUMN health_record.vital_sign.id              IS 'Primary key - UUIDv7 assigned by the application.';
COMMENT ON COLUMN health_record.vital_sign.value           IS 'The reading, in the unit of its type. PHI.';
-- … one COMMENT ON per column …

--rollback DROP TABLE health_record.vital_sign;
```

### The migration test

`LiquibaseMigrationTest` (in `src/integrationTest`) runs the real changelog against an empty
Postgres container, in three ways: it applies cleanly and creates the schema; a second run is a
no-op; and a full rollback (every changeset's `--rollback`, newest first) leaves no schema, after
which the changelog applies again. Kit:
`kit/common/src/integrationTest/java/{{rootPath}}/integration/LiquibaseMigrationTest.java`.

Templates: `templates/common/resources/db/changelog/create-{{table-kebab}}-table.sql`,
`templates/common/resources/db/changelog/master-include.yaml`.

### Rules

- **Convention** Changesets live in `src/main/resources/db/changelog/`, one new SQL file per change, appended to `db.changelog-master.yaml` as an `include` (under tenancy, to the changelog of `tenant/`, `ref/` or `platform/`).
- **Convention** Never edit an applied changeset file; a fix is a new file. One edited after it shipped carries `--validCheckSum:` with its earlier checksum (`ANY`, with a comment, only where a changelog parameter or a kit placeholder makes it differ per database or service), and the schema change the edit made is a new changeset for the databases that applied it (F95). `check-skill.sh changesets` holds the skill's own changesets (kit, platform services, demos; not templates) to this: a changeset under `src/main/resources/` that is changed or gone since the merge base with `origin/main` fails without that line. A changeset that was `runOnChange:true` when applied may change: Liquibase runs it again.
- **Enforced (kit)** `LiquibaseMigrationTest` applies every changeset to an empty Postgres, again as a no-op, and rolls every one back.
- **Enforced** Every changeset file is formatted SQL with a `--changeset` id and a `--rollback` (`check-skill.sh templates` for the skill's own files; the rollback test for a service). (accepted: P13)
- **Convention** No `IF NOT EXISTS` on tables or indexes; only `CREATE SCHEMA IF NOT EXISTS`. (decided: D12)
- **Convention** A role a changeset names through a changelog parameter is always quoted, `GRANT … TO "${runtimeUser}"`, never `TO ${runtimeUser}`: a login name may hold a `-` (`flags-app`, `app_health-record`, §18), which Postgres refuses unquoted. `check-skill.sh platform` refuses an unquoted one in the platform services' changesets; the flags server's `RuntimeUserNameIntegrationTest` applies its changelog for `flags-app`.
- **Convention** Migrations run at startup until a service runs several replicas on Kubernetes; then a job runs them before the deploy: `--elioo.migrate=deploy` as the migrator, with `LIQUIBASE_AT_STARTUP=false` on the app. (decided: D12, accepted: P51)
- **Enforced (kit)** Under tenancy Liquibase never runs at start-up: `spring.liquibase.enabled=true` refuses the start, and the migrator applies `tenant/` to every tenant schema and `ref/` and `platform/` once per database (`TenancyStartupCheck`, `MigrateTenantsIntegrationTest`). (accepted: P51)
- **Convention** Under tenancy a changeset only adds (expand, then contract); a removal ships in a later release, once no running code reads it. (accepted: P51)
- **Convention** Tables are snake_case singular with a named schema (a tenant table names none, §18), a `uuid` primary key (UUIDv7), named foreign keys, NOT NULL audit columns with no default, and `deleted_at` (exceptions: `idempotency_key`, §9; `outbox_event` and `*_view`, §16; a `ref` table, written by an import job, has no audit columns, soft delete or tenant column, §18). (decided: D10, D11)
- **Convention** Indexes for live-row queries are partial: `WHERE deleted_at IS NULL`.
- **Convention** Every rule the domain enforces has a `CHECK` (or other constraint) in the database.
- **Convention** `COMMENT ON` the table and every column; PHI columns are marked.
- **Convention** A Flyway repo keeps Flyway; no Liquibase files are added to it.

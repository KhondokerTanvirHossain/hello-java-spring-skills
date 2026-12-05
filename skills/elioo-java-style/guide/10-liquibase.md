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
  everywhere it was applied. A fix is a new file.
- The app runs the migrations over JDBC at startup (`spring.liquibase.*`); it uses R2DBC
  otherwise. Liquibase's lock table keeps two replicas from migrating at once. When a service
  runs as several replicas on Kubernetes, migrations move to a job before the deploy and the
  app's database user loses DDL rights. (decided: D12)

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
    value            numeric(8, 2)          NOT NULL,
    secondary_value  numeric(8, 2),
    unit             character varying(16)  NOT NULL,
    measured_at      timestamp with time zone NOT NULL,
    created_by       character varying(128) NOT NULL,
    created_at       timestamp with time zone NOT NULL,
    updated_by       character varying(128) NOT NULL,
    updated_at       timestamp with time zone NOT NULL,
    deleted_at       timestamp with time zone,
    CONSTRAINT vital_sign_pkey PRIMARY KEY (id),
    CONSTRAINT vital_sign_patient_id_fkey FOREIGN KEY (patient_id)
        REFERENCES health_record.patient (id),
    CONSTRAINT vital_sign_shape_chk CHECK (
        (type = 'BLOOD_PRESSURE') = (secondary_value IS NOT NULL)
    )
);

CREATE INDEX idx_vital_sign_patient_type_measured
    ON health_record.vital_sign (patient_id, type, measured_at DESC)
    WHERE deleted_at IS NULL;

COMMENT ON TABLE  health_record.vital_sign                 IS 'Vital-sign readings recorded by a patient.';
COMMENT ON COLUMN health_record.vital_sign.id              IS 'Primary key - UUIDv7 assigned by the application.';
COMMENT ON COLUMN health_record.vital_sign.value           IS 'Primary value; systolic for BLOOD_PRESSURE. PHI.';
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

- **Convention** Changesets live in `src/main/resources/db/changelog/`, one new SQL file per change, appended to `db.changelog-master.yaml` as an `include`.
- **Convention** Never edit an applied changeset file; a fix is a new file.
- **Enforced (kit)** `LiquibaseMigrationTest` applies every changeset to an empty Postgres, again as a no-op, and rolls every one back.
- **Enforced** Every changeset file is formatted SQL with a `--changeset` id and a `--rollback` (`check-skill.sh templates` for the skill's own files; the rollback test for a service). (accepted: P13)
- **Convention** No `IF NOT EXISTS` on tables or indexes; only `CREATE SCHEMA IF NOT EXISTS`. (decided: D12)
- **Convention** Migrations run at startup until a service runs several replicas on Kubernetes; then a job runs them before the deploy. (decided: D12)
- **Convention** Tables are snake_case singular with a named schema, a `uuid` primary key (UUIDv7), named foreign keys, NOT NULL audit columns with no default, and `deleted_at` (exceptions: `outbox_event` and `*_view`, §16). (decided: D10, D11)
- **Convention** Indexes for live-row queries are partial: `WHERE deleted_at IS NULL`.
- **Convention** Every rule the domain enforces has a `CHECK` (or other constraint) in the database.
- **Convention** `COMMENT ON` the table and every column; PHI columns are marked.
- **Convention** A Flyway repo keeps Flyway; no Liquibase files are added to it.

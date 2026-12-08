--liquibase formatted sql

--changeset elioo:2026-12-08-create-migration-report-table
--comment: The latest migration report of each (tenant, service, context), read from platform.tenant-migration.v1 (P51, R3).
-- A stated exception to the table rules (GUIDE §10): the key is (tenant, service, context); a newer report
-- replaces the older one, and what each said is in the topic.
CREATE TABLE registry.migration_report (
    tenant_id   text        NOT NULL REFERENCES registry.tenant (id),
    service     text        NOT NULL CHECK (service ~ '^[a-z][a-z0-9-]{0,62}$'),
    context     text        NOT NULL CHECK (context ~ '^[a-z][a-z0-9_]{0,24}$'),
    status      text        NOT NULL CHECK (status IN ('succeeded', 'failed')),
    error       text,
    reported_at timestamptz NOT NULL,
    received_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, service, context)
);

COMMENT ON TABLE registry.migration_report IS 'The latest migration report of each tenant, service and context (P51). A stated exception to the table rules: a newer report replaces the older.';
COMMENT ON COLUMN registry.migration_report.tenant_id IS 'The tenant migrated.';
COMMENT ON COLUMN registry.migration_report.service IS 'The service whose migrator reported.';
COMMENT ON COLUMN registry.migration_report.context IS 'The bounded context whose schema was migrated.';
COMMENT ON COLUMN registry.migration_report.status IS 'succeeded or failed.';
COMMENT ON COLUMN registry.migration_report.error IS 'Why a failed migration failed; never holds a secret.';
COMMENT ON COLUMN registry.migration_report.reported_at IS 'When the migrator made the report (its own clock); counts toward an attempt only when on or after the attempt''s start.';
COMMENT ON COLUMN registry.migration_report.received_at IS 'When the registry read the report.';

--rollback DROP TABLE registry.migration_report;

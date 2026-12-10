--liquibase formatted sql

--changeset elioo:2026-12-09-add-tenant-columns
--comment: The tenant a row belongs to (T§5.7, R7): the slug from the record's tenant-id header; null for a row of no tenant, as every row was before.
-- A stated exception to the table rules (GUIDE §10), as the tables themselves. The column is nullable and the
-- rows already stored keep null. A tenant's streams are named <slug>/<topic>:<partition>, so the column repeats
-- what the stream says; the verifier reports a row where the two differ. The new columns go on the partitioned
-- parents and reach every partition, those made later included.
ALTER TABLE audit.audit_event ADD COLUMN tenant_id text
    CONSTRAINT audit_event_tenant_id_check CHECK (tenant_id IS NULL OR tenant_id ~ '^[a-z][a-z0-9-]{1,30}$');
ALTER TABLE audit.activity_record ADD COLUMN tenant_id text
    CONSTRAINT activity_record_tenant_id_check CHECK (tenant_id IS NULL OR tenant_id ~ '^[a-z][a-z0-9-]{1,30}$');
ALTER TABLE audit.audit_quarantine ADD COLUMN tenant_id text
    CONSTRAINT audit_quarantine_tenant_id_check CHECK (tenant_id IS NULL OR tenant_id ~ '^[a-z][a-z0-9-]{1,30}$');

CREATE INDEX audit_event_tenant_idx ON audit.audit_event (tenant_id, occurred_at);
CREATE INDEX activity_record_tenant_idx ON audit.activity_record (tenant_id, occurred_at);

COMMENT ON COLUMN audit.audit_event.tenant_id IS 'The tenant slug from the record''s tenant-id header; null when the record had none. A stated exception to the table rules.';
COMMENT ON COLUMN audit.activity_record.tenant_id IS 'The tenant slug from the record''s tenant-id header; null when the record had none. A stated exception to the table rules.';
COMMENT ON COLUMN audit.audit_quarantine.tenant_id IS 'The tenant slug from the record''s tenant-id header when it is a valid one; null otherwise.';

--rollback DROP INDEX audit.activity_record_tenant_idx;
--rollback DROP INDEX audit.audit_event_tenant_idx;
--rollback ALTER TABLE audit.audit_quarantine DROP COLUMN tenant_id;
--rollback ALTER TABLE audit.activity_record DROP COLUMN tenant_id;
--rollback ALTER TABLE audit.audit_event DROP COLUMN tenant_id;

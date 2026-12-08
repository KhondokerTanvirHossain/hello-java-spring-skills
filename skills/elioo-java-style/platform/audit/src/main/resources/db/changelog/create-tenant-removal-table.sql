--liquibase formatted sql

--changeset elioo:2026-12-09-create-tenant-removal-table
--comment: The head of each stream of a tenant whose streams were removed, so a digest signed before the removal still checks.
-- A stated exception to the table rules (GUIDE §10): no audit columns, no soft delete, no UUIDv7 id. Written once, by
-- audit.remove_tenant_streams (the owner's function), never changed. The runtime user reads it (the verification
-- needs the removed heads) and has no other privilege on it: it cannot write a removal itself.
CREATE TABLE audit.tenant_removal (
    tenant_id  text        NOT NULL CHECK (tenant_id ~ '^[a-z][a-z0-9-]{1,30}$'),
    stream     text        NOT NULL,
    last_seq   bigint      NOT NULL,
    last_hash  char(64)    NOT NULL,
    removed_at timestamptz NOT NULL,
    command_id uuid        NOT NULL,
    PRIMARY KEY (tenant_id, stream)
);

COMMENT ON TABLE audit.tenant_removal IS 'The last head of each stream removed with its tenant (T§5.7): the verification accepts a digest older than the removal against it. A stated exception to the table rules: written once.';
COMMENT ON COLUMN audit.tenant_removal.tenant_id IS 'The removed tenant''s slug. A stated exception to the table rules.';
COMMENT ON COLUMN audit.tenant_removal.stream IS 'The removed stream, <slug>/<topic>:<partition>. A stated exception to the table rules.';
COMMENT ON COLUMN audit.tenant_removal.last_seq IS 'The seq of the stream''s last row when it was removed. A stated exception to the table rules.';
COMMENT ON COLUMN audit.tenant_removal.last_hash IS 'That row''s hash. A stated exception to the table rules.';
COMMENT ON COLUMN audit.tenant_removal.removed_at IS 'When the streams were removed. A stated exception to the table rules.';
COMMENT ON COLUMN audit.tenant_removal.command_id IS 'The registry''s remove-audit command that removed them. A stated exception to the table rules.';

GRANT SELECT ON audit.tenant_removal TO "${runtimeUser}";

--rollback DROP TABLE audit.tenant_removal;

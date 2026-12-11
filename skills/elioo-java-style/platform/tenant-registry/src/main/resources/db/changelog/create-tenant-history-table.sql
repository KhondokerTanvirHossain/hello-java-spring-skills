--liquibase formatted sql

--changeset elioo:2026-12-08-create-tenant-history-table
--comment: What was done to each tenant, by whom and when, append-only (P51, R13): the registry's own trail, shown per tenant.
-- A stated exception to the table rules (GUIDE §10): append-only, so no audit columns and no soft delete. The
-- runtime user can only insert and read it (changeset grant-runtime-user.sql).
CREATE TABLE registry.tenant_history (
    id        uuid        PRIMARY KEY,
    tenant_id text        NOT NULL REFERENCES registry.tenant (id),
    at        timestamptz NOT NULL,
    actor     text        NOT NULL CHECK (length(actor) BETWEEN 1 AND 200),
    action    text        NOT NULL CHECK (action ~ '^[a-z][a-z0-9._-]{0,60}$'),
    detail    jsonb       CHECK (detail IS NULL OR jsonb_typeof(detail) = 'object')
);

CREATE INDEX idx_tenant_history_tenant ON registry.tenant_history (tenant_id, at);

COMMENT ON TABLE registry.tenant_history IS 'The registry''s append-only trail of what was done to each tenant (P51). A stated exception to the table rules: no update, no delete.';
COMMENT ON COLUMN registry.tenant_history.id IS 'UUIDv7.';
COMMENT ON COLUMN registry.tenant_history.tenant_id IS 'The tenant the action was about.';
COMMENT ON COLUMN registry.tenant_history.at IS 'When it happened.';
COMMENT ON COLUMN registry.tenant_history.actor IS 'Who did it: a platform admin''s name, or the engine.';
COMMENT ON COLUMN registry.tenant_history.action IS 'What was done, such as created, step.done, suspended, handed-over.';
COMMENT ON COLUMN registry.tenant_history.detail IS 'The action''s facts; never a password, a secret or a token.';

--rollback DROP TABLE registry.tenant_history;

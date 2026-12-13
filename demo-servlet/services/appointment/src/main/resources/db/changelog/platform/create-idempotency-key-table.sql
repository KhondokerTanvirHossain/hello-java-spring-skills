--liquibase formatted sql

--changeset elioo:2026-11-21-create-platform-idempotency-key-table
--validCheckSum: ANY
--comment: Claimed Idempotency-Keys and the result each one produced, of every tenant in this database (P44, P51), so a retried write replays instead of running twice.
-- A stated exception to the table rules (GUIDE §10): no id, no audit columns and no soft delete; the key holds the
-- tenant (R10). A key is written once in a tenant's transaction, completed in it, and deleted when it expires.
-- tenant_id is never named by a writer: it is the transaction's app.tenant. With no app.tenant the default raises; in a
-- session that has already run SET LOCAL app.tenant it is '' (the setting stays defined), which the CHECK refuses.
-- Edited once after it was applied (F18 quoted the app login), so it accepts ANY checksum (F95, GUIDE §10): the kit
-- renders the date and the service's name into this text, so the earlier checksum differs per service and no single
-- value could be listed here. For a login that applied unquoted the policy and grant are the same. Never edit it again.
CREATE TABLE platform.idempotency_key (
    tenant_id    text        NOT NULL DEFAULT current_setting('app.tenant') CHECK (tenant_id <> ''),
    scope        text        NOT NULL,
    idem_key     text        NOT NULL,
    fingerprint  text        NOT NULL,
    result_type  text,
    result_id    uuid,
    status_code  int,
    created_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, scope, idem_key)
);

CREATE INDEX idempotency_key_created_at_idx ON platform.idempotency_key (created_at);

-- Row-level security (R9): a tenant role (through tenant_platform) reads and writes only its own tenant's keys; the
-- purge, as the app login, reaches every row. The owner is the migrator, which RLS does not bind, so no FORCE.
ALTER TABLE platform.idempotency_key ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_rows ON platform.idempotency_key TO tenant_platform
    USING (tenant_id = current_setting('app.tenant', true))
    WITH CHECK (tenant_id = current_setting('app.tenant', true));
CREATE POLICY service_jobs ON platform.idempotency_key TO "app_appointment" USING (true);

-- A tenant transaction claims, replays and completes keys; the purge reads and deletes them. It locks the rows it
-- deletes (FOR UPDATE SKIP LOCKED), which Postgres allows only with UPDATE privilege; the policy still reaches every row.
GRANT SELECT, INSERT, UPDATE ON platform.idempotency_key TO tenant_platform;
GRANT SELECT, UPDATE, DELETE ON platform.idempotency_key TO "app_appointment";

COMMENT ON TABLE platform.idempotency_key IS 'Idempotency-Keys and their results, of every tenant in this database (P44, P51). A stated exception to the table rules (P50, P44, P51): composite key with the tenant, no audit columns, rows are deleted on expiry; one table per database, under row-level security.';
COMMENT ON COLUMN platform.idempotency_key.tenant_id IS 'The tenant whose transaction claimed the key: the transaction''s app.tenant, never named by a writer (R9). A stated exception to the table rules.';
COMMENT ON COLUMN platform.idempotency_key.scope IS 'The caller''s subject; a key is only unique within it and its tenant. A stated exception to the table rules.';
COMMENT ON COLUMN platform.idempotency_key.idem_key IS 'The client''s Idempotency-Key header value. A stated exception to the table rules.';
COMMENT ON COLUMN platform.idempotency_key.fingerprint IS 'SHA-256 of the request; a key sent with another request is refused. A stated exception to the table rules.';
COMMENT ON COLUMN platform.idempotency_key.result_type IS 'The kind of thing the request created; null while it runs. A stated exception to the table rules.';
COMMENT ON COLUMN platform.idempotency_key.result_id IS 'The id of what the request created; null while it runs. A stated exception to the table rules.';
COMMENT ON COLUMN platform.idempotency_key.status_code IS 'The HTTP status first answered, replayed on a retry; null while it runs. A stated exception to the table rules.';
COMMENT ON COLUMN platform.idempotency_key.created_at IS 'When the key was claimed; expiry counts from here. A stated exception to the table rules.';

--rollback DROP TABLE platform.idempotency_key;

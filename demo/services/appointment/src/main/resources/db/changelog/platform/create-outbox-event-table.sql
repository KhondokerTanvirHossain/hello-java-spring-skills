--liquibase formatted sql

--changeset elioo:2026-11-21-create-platform-outbox-event-table
--validCheckSum: ANY
--comment: Events waiting for the relay and events already sent, of every tenant in this database (P50, P51): a change and its event commit in the tenant's transaction.
-- A stated exception to the table rules (GUIDE §10): seq bigserial as the key, a tenant_id column, no audit columns
-- and no soft delete. A row is written once in a tenant's transaction, marked published by the relay, and deleted after
-- the retention. One relay per database reads it, in seq order, as the app login.
-- tenant_id is never named by a writer: it is the transaction's app.tenant. With no app.tenant the default raises; in a
-- session that has already run SET LOCAL app.tenant it is '' (the setting stays defined), which the CHECK refuses.
-- Edited once after it was applied (F18 quoted the app login), so it accepts ANY checksum (F95, GUIDE §10): the kit
-- renders the date and the service's name into this text, so the earlier checksum differs per service and no single
-- value could be listed here. For a login that applied unquoted the policy and grant are the same. Never edit it again.
CREATE TABLE platform.outbox_event (
    seq           bigserial   PRIMARY KEY,
    id            uuid        NOT NULL UNIQUE,
    tenant_id     text        NOT NULL DEFAULT current_setting('app.tenant') CHECK (tenant_id <> ''),
    topic         text        NOT NULL,
    event_key     text        NOT NULL,
    headers       jsonb       NOT NULL,
    payload       jsonb,
    created_at    timestamptz NOT NULL DEFAULT now(),
    published_at  timestamptz
);

CREATE INDEX idx_outbox_event_unpublished ON platform.outbox_event (seq) WHERE published_at IS NULL;
CREATE INDEX idx_outbox_event_published ON platform.outbox_event (published_at) WHERE published_at IS NOT NULL;

-- Row-level security (R9): a tenant role (through tenant_platform) writes only its own tenant's rows; the relay and the
-- cleanup jobs, as the app login, reach every row. The owner is the migrator, which RLS does not bind, so no FORCE.
ALTER TABLE platform.outbox_event ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_rows ON platform.outbox_event TO tenant_platform
    USING (tenant_id = current_setting('app.tenant', true))
    WITH CHECK (tenant_id = current_setting('app.tenant', true));
CREATE POLICY service_jobs ON platform.outbox_event TO "app_appointment" USING (true);

-- A tenant transaction only adds events; the relay reads, marks and deletes them.
GRANT INSERT ON platform.outbox_event TO tenant_platform;
GRANT USAGE ON SEQUENCE platform.outbox_event_seq_seq TO tenant_platform;
GRANT SELECT, UPDATE, DELETE ON platform.outbox_event TO "app_appointment";

COMMENT ON TABLE platform.outbox_event IS 'Events of every tenant in this database, sent to Kafka in seq order by the relay (P50, P51). A stated exception to the table rules (P50, P44, P51): seq key, tenant_id column, no audit columns, rows are deleted after the retention; one table per database, under row-level security.';
COMMENT ON COLUMN platform.outbox_event.seq IS 'The order of sending; taken at insert, after the entity row''s lock, so it follows commit order per key. A stated exception to the table rules.';
COMMENT ON COLUMN platform.outbox_event.id IS 'The event''s id (UUIDv7), sent as the ce_id header. A stated exception to the table rules.';
COMMENT ON COLUMN platform.outbox_event.tenant_id IS 'The tenant whose transaction wrote the event: the transaction''s app.tenant, never named by a writer (R9). A stated exception to the table rules.';
COMMENT ON COLUMN platform.outbox_event.topic IS 'The topic, <service>.<entity>.v<n>. A stated exception to the table rules.';
COMMENT ON COLUMN platform.outbox_event.event_key IS 'The record key. A stated exception to the table rules.';
COMMENT ON COLUMN platform.outbox_event.headers IS 'The record headers: CloudEvents attributes, content-type, and the request''s traceparent and baggage. A stated exception to the table rules.';
COMMENT ON COLUMN platform.outbox_event.payload IS 'The record value, the event envelope; null is a tombstone. A stated exception to the table rules.';
COMMENT ON COLUMN platform.outbox_event.created_at IS 'When the event was written; the backlog''s age counts from here. A stated exception to the table rules.';
COMMENT ON COLUMN platform.outbox_event.published_at IS 'When Kafka acknowledged the event; null while it waits. Retention counts from here. A stated exception to the table rules.';

--rollback DROP TABLE platform.outbox_event;

--liquibase formatted sql

--changeset elioo:2026-12-05-create-outbox-event-table
--comment: Events waiting for the relay and events already sent (P50, GUIDE §16): a change and its event commit in one transaction.
-- A stated exception to the table rules (GUIDE §10): seq bigserial as the key, no audit columns and no soft delete.
-- A row is written once in the writer's transaction, marked published by the relay, and deleted after the retention.
CREATE TABLE appointment.outbox_event (
    seq           bigserial   PRIMARY KEY,
    id            uuid        NOT NULL UNIQUE,
    topic         text        NOT NULL,
    event_key     text        NOT NULL,
    headers       jsonb       NOT NULL,
    payload       jsonb,
    created_at    timestamptz NOT NULL DEFAULT now(),
    published_at  timestamptz
);

CREATE INDEX idx_outbox_event_unpublished ON appointment.outbox_event (seq) WHERE published_at IS NULL;
CREATE INDEX idx_outbox_event_published ON appointment.outbox_event (published_at) WHERE published_at IS NOT NULL;

COMMENT ON TABLE appointment.outbox_event IS 'Events of this service''s data changes, sent to Kafka in seq order by the relay (P50). A stated exception to the table rules: seq key, no audit columns, rows are deleted after the retention.';
COMMENT ON COLUMN appointment.outbox_event.seq IS 'The order of sending; taken at insert, after the entity row''s lock, so it follows commit order per key. A stated exception to the table rules.';
COMMENT ON COLUMN appointment.outbox_event.id IS 'The event''s id (UUIDv7), sent as the ce_id header. A stated exception to the table rules.';
COMMENT ON COLUMN appointment.outbox_event.topic IS 'The topic, <service>.<entity>.v<n>. A stated exception to the table rules.';
COMMENT ON COLUMN appointment.outbox_event.event_key IS 'The record key: the entity id as text. A stated exception to the table rules.';
COMMENT ON COLUMN appointment.outbox_event.headers IS 'The record headers: CloudEvents attributes, content-type, and the request''s traceparent and baggage. A stated exception to the table rules.';
COMMENT ON COLUMN appointment.outbox_event.payload IS 'The record value, the event envelope; null is a tombstone. A stated exception to the table rules.';
COMMENT ON COLUMN appointment.outbox_event.created_at IS 'When the event was written; the backlog''s age counts from here. A stated exception to the table rules.';
COMMENT ON COLUMN appointment.outbox_event.published_at IS 'When Kafka acknowledged the event; null while it waits. Retention counts from here. A stated exception to the table rules.';

--rollback DROP TABLE appointment.outbox_event;

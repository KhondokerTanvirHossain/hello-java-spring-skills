--liquibase formatted sql

--changeset elioo:2026-12-06-create-audit-event-table
--comment: One row per audit event a service recorded or the console made: the hash-chained audit trail.
-- A stated exception to the table rules (GUIDE §10): no audit columns, no soft delete, no UUIDv7 id. A row
-- is written once and never changed or deleted by the service; it leaves only when its monthly partition
-- is dropped by the retention run mode. Partitioned by month on occurred_at, which the console searches by.
CREATE TABLE audit.audit_event (
    stream            text        NOT NULL,
    seq               bigint      NOT NULL,
    audit_id          uuid        NOT NULL,
    service           text        NOT NULL,
    service_version   text        NOT NULL,
    entity_type       text        NOT NULL,
    entity_id         uuid,
    action            text        NOT NULL,
    actor             text        NOT NULL,
    actor_type        text        NOT NULL,
    actor_roles       text[]      NOT NULL DEFAULT '{}',
    occurred_at       timestamptz NOT NULL,
    received_at       timestamptz NOT NULL,
    trace_id          text,
    client_request_id text,
    changes           jsonb       NOT NULL DEFAULT '{}',
    purpose           text,
    subject_id        uuid,
    prev_hash         char(64)    NOT NULL,
    hash              char(64)    NOT NULL,
    CONSTRAINT audit_event_actor_type_check CHECK (actor_type IN ('USER', 'SYSTEM', 'AUDITOR')),
    PRIMARY KEY (stream, seq, occurred_at)
) PARTITION BY RANGE (occurred_at);

-- Anything outside the months that exist lands here, so no event is ever refused for its date.
CREATE TABLE audit.audit_event_default PARTITION OF audit.audit_event DEFAULT;

CREATE INDEX audit_event_subject_idx ON audit.audit_event (subject_id, occurred_at);
CREATE INDEX audit_event_entity_idx ON audit.audit_event (entity_type, entity_id, occurred_at);
CREATE INDEX audit_event_actor_idx ON audit.audit_event (actor, occurred_at);
CREATE INDEX audit_event_trace_idx ON audit.audit_event (trace_id);

COMMENT ON TABLE audit.audit_event IS 'The audit trail: one row per recorded change, read or console action, hash-chained per stream (GUIDE §17). A stated exception to the table rules: written once, never changed; partitioned by month on occurred_at.';
COMMENT ON COLUMN audit.audit_event.stream IS 'The chain this row belongs to: <topic>:<partition>, or console for the console''s and the run modes'' own rows. A stated exception to the table rules.';
COMMENT ON COLUMN audit.audit_event.seq IS 'The row''s position in its stream, from 1, set by the writer from stream_head. A stated exception to the table rules.';
COMMENT ON COLUMN audit.audit_event.audit_id IS 'The event''s id, from the recording service (UUIDv7); one event is stored once (audit_dedupe). A stated exception to the table rules.';
COMMENT ON COLUMN audit.audit_event.service IS 'The service that recorded the event. A stated exception to the table rules.';
COMMENT ON COLUMN audit.audit_event.service_version IS 'The recording service''s version, so a change traces to the release that made it. A stated exception to the table rules.';
COMMENT ON COLUMN audit.audit_event.entity_type IS 'What was touched, a type name. A stated exception to the table rules.';
COMMENT ON COLUMN audit.audit_event.entity_id IS 'The touched entity''s id; null for a list read. A stated exception to the table rules.';
COMMENT ON COLUMN audit.audit_event.action IS 'CREATED, UPDATED, DELETED, VIEWED or a domain word. A stated exception to the table rules.';
COMMENT ON COLUMN audit.audit_event.actor IS 'Who acted: the caller''s subject, system:<job>, or the auditor. A stated exception to the table rules.';
COMMENT ON COLUMN audit.audit_event.actor_type IS 'USER, SYSTEM or AUDITOR; only the console writes AUDITOR. A stated exception to the table rules.';
COMMENT ON COLUMN audit.audit_event.actor_roles IS 'The actor''s roles at the time; empty for a system actor. A stated exception to the table rules.';
COMMENT ON COLUMN audit.audit_event.occurred_at IS 'When it happened, from the recording service''s clock, microsecond precision; the partition key. A stated exception to the table rules.';
COMMENT ON COLUMN audit.audit_event.received_at IS 'When the audit service stored it. A stated exception to the table rules.';
COMMENT ON COLUMN audit.audit_event.trace_id IS 'The request''s trace id, to open the trace; null when there was none. A stated exception to the table rules.';
COMMENT ON COLUMN audit.audit_event.client_request_id IS 'The caller''s Idempotency-Key or request id, when one was sent. A stated exception to the table rules.';
COMMENT ON COLUMN audit.audit_event.changes IS 'Per field {before, after}, never a secret field; empty for a read. A stated exception to the table rules.';
COMMENT ON COLUMN audit.audit_event.purpose IS 'Why a sensitive read happened, an upper-case word; null otherwise. A stated exception to the table rules.';
COMMENT ON COLUMN audit.audit_event.subject_id IS 'The person the data is about, for searches by subject; null when none. A stated exception to the table rules.';
COMMENT ON COLUMN audit.audit_event.prev_hash IS 'The previous row''s hash in the stream; 64 zeros for the first. A stated exception to the table rules.';
COMMENT ON COLUMN audit.audit_event.hash IS 'hex(SHA-256(prev_hash || canonical JSON of the row''s recorded fields)). A stated exception to the table rules.';

--rollback DROP TABLE audit.audit_event;

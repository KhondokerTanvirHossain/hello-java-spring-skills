--liquibase formatted sql

--changeset elioo:2026-12-06-create-activity-record-table
--comment: One row per request the gateway answered: who used the system, from where, and what it did.
-- A stated exception to the table rules (GUIDE §10): no audit columns, no soft delete, no UUIDv7 id
-- guarantee (the gateway makes the id). Written once; leaves when its monthly partition is dropped. No
-- hash chain, and a duplicate is tolerated.
CREATE TABLE audit.activity_record (
    id               uuid        NOT NULL,
    occurred_at      timestamptz NOT NULL,
    received_at      timestamptz NOT NULL,
    user_id          text,
    method           text        NOT NULL,
    route            text        NOT NULL,
    status           int         NOT NULL,
    duration_ms      int         NOT NULL,
    trace_id         text,
    client_ip        inet,
    app_version      text,
    platform         text,
    gateway_instance text,
    PRIMARY KEY (id, occurred_at)
) PARTITION BY RANGE (occurred_at);

CREATE TABLE audit.activity_record_default PARTITION OF audit.activity_record DEFAULT;

CREATE INDEX activity_record_user_idx ON audit.activity_record (user_id, occurred_at);
CREATE INDEX activity_record_ip_idx ON audit.activity_record (client_ip, occurred_at);
CREATE INDEX activity_record_trace_idx ON audit.activity_record (trace_id);

COMMENT ON TABLE audit.activity_record IS 'The gateway''s activity records (GUIDE §17): one per request, kept 180 days by default. A stated exception to the table rules: written once; partitioned by month on occurred_at.';
COMMENT ON COLUMN audit.activity_record.id IS 'The record''s id, made by the gateway. A stated exception to the table rules.';
COMMENT ON COLUMN audit.activity_record.occurred_at IS 'When the gateway answered; the partition key. A stated exception to the table rules.';
COMMENT ON COLUMN audit.activity_record.received_at IS 'When the audit service stored it. A stated exception to the table rules.';
COMMENT ON COLUMN audit.activity_record.user_id IS 'The token''s subject; null for a public route. A stated exception to the table rules.';
COMMENT ON COLUMN audit.activity_record.method IS 'The HTTP method. A stated exception to the table rules.';
COMMENT ON COLUMN audit.activity_record.route IS 'The path with every id segment masked as {id} and no query string. A stated exception to the table rules.';
COMMENT ON COLUMN audit.activity_record.status IS 'The HTTP status answered. A stated exception to the table rules.';
COMMENT ON COLUMN audit.activity_record.duration_ms IS 'How long the gateway took, in milliseconds. A stated exception to the table rules.';
COMMENT ON COLUMN audit.activity_record.trace_id IS 'The request''s trace id. A stated exception to the table rules.';
COMMENT ON COLUMN audit.activity_record.client_ip IS 'The caller''s address as the gateway saw it. A stated exception to the table rules.';
COMMENT ON COLUMN audit.activity_record.app_version IS 'The client app''s version, from its user agent: name and version only. A stated exception to the table rules.';
COMMENT ON COLUMN audit.activity_record.platform IS 'The client''s platform, from its user agent: name and version only. A stated exception to the table rules.';
COMMENT ON COLUMN audit.activity_record.gateway_instance IS 'Which gateway instance answered. A stated exception to the table rules.';

--rollback DROP TABLE audit.activity_record;

--liquibase formatted sql

--changeset elioo:2026-12-04-create-idempotency-key-table
--comment: Claimed Idempotency-Keys and the result each one produced (P44), so a retried write replays instead of running twice.
-- A stated exception to the table rules (GUIDE §10): no id, no audit columns and no soft delete.
-- A key is written once, never edited, and deleted when it expires.
CREATE TABLE appointment.idempotency_key (
    scope        text        NOT NULL,
    idem_key     text        NOT NULL,
    fingerprint  text        NOT NULL,
    result_type  text,
    result_id    uuid,
    status_code  int,
    created_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (scope, idem_key)
);

CREATE INDEX idempotency_key_created_at_idx ON appointment.idempotency_key (created_at);

COMMENT ON TABLE appointment.idempotency_key IS 'Idempotency-Keys and their results (P44). A stated exception to the table rules: composite key, no audit columns, rows are deleted on expiry.';
COMMENT ON COLUMN appointment.idempotency_key.scope IS 'The caller''s subject; a key is only unique within it. A stated exception to the table rules.';
COMMENT ON COLUMN appointment.idempotency_key.idem_key IS 'The client''s Idempotency-Key header value. A stated exception to the table rules.';
COMMENT ON COLUMN appointment.idempotency_key.fingerprint IS 'SHA-256 of the request; a key sent with another request is refused. A stated exception to the table rules.';
COMMENT ON COLUMN appointment.idempotency_key.result_type IS 'The kind of thing the request created; null while it runs. A stated exception to the table rules.';
COMMENT ON COLUMN appointment.idempotency_key.result_id IS 'The id of what the request created; null while it runs. A stated exception to the table rules.';
COMMENT ON COLUMN appointment.idempotency_key.status_code IS 'The HTTP status first answered, replayed on a retry; null while it runs. A stated exception to the table rules.';
COMMENT ON COLUMN appointment.idempotency_key.created_at IS 'When the key was claimed; expiry counts from here. A stated exception to the table rules.';

--rollback DROP TABLE appointment.idempotency_key;

--liquibase formatted sql

--changeset elioo:2026-12-06-create-audit-dedupe-table
--comment: The audit ids already stored, so a record Kafka delivers twice is stored once.
-- A stated exception to the table rules (GUIDE §10): no audit columns, no soft delete, no UUIDv7 id (the id
-- is the event's). Unpartitioned on purpose: a unique key on audit_event would have to include its
-- partition key. Inserted in the same transaction as the audit row; pruned after 30 days.
CREATE TABLE audit.audit_dedupe (
    audit_id    uuid        PRIMARY KEY,
    received_at timestamptz NOT NULL
);

CREATE INDEX audit_dedupe_received_at_idx ON audit.audit_dedupe (received_at);

COMMENT ON TABLE audit.audit_dedupe IS 'Audit ids already stored (GUIDE §17), so a duplicate delivery is skipped. A stated exception to the table rules: no id of its own, rows are deleted after 30 days by the retention run mode.';
COMMENT ON COLUMN audit.audit_dedupe.audit_id IS 'The event''s audit id; a second insert of it fails, and the record is skipped. A stated exception to the table rules.';
COMMENT ON COLUMN audit.audit_dedupe.received_at IS 'When the id was first stored; the retention run counts from it. A stated exception to the table rules.';

--rollback DROP TABLE audit.audit_dedupe;

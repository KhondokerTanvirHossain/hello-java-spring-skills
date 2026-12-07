--liquibase formatted sql

--changeset elioo:2026-12-06-create-audit-quarantine-table
--comment: Raw Kafka records the service could not read or store for any reason but a transient one. Nothing audit is dead-lettered.
-- A stated exception to the table rules (GUIDE §10): no audit columns, no soft delete. Written once; kept
-- as long as the audit trail. The error class only, never the exception's message, which can quote the data.
CREATE TABLE audit.audit_quarantine (
    id             uuid        PRIMARY KEY,
    topic          text        NOT NULL,
    partition      int         NOT NULL,
    record_offset  bigint      NOT NULL,
    record_key     bytea,
    record_value   bytea,
    headers        jsonb       NOT NULL DEFAULT '{}',
    error_class    text        NOT NULL,
    quarantined_at timestamptz NOT NULL
);

CREATE INDEX audit_quarantine_source_idx ON audit.audit_quarantine (topic, partition, record_offset);

COMMENT ON TABLE audit.audit_quarantine IS 'Records put aside instead of dead-lettered (GUIDE §17); the console shows their count and a metric alerts on it. A stated exception to the table rules: written once.';
COMMENT ON COLUMN audit.audit_quarantine.id IS 'The quarantine row''s own id (UUIDv7).';
COMMENT ON COLUMN audit.audit_quarantine.topic IS 'The record''s source topic.';
COMMENT ON COLUMN audit.audit_quarantine.partition IS 'The record''s source partition.';
COMMENT ON COLUMN audit.audit_quarantine.record_offset IS 'The record''s offset in its partition.';
COMMENT ON COLUMN audit.audit_quarantine.record_key IS 'The raw key, as the broker held it; null when the record had none.';
COMMENT ON COLUMN audit.audit_quarantine.record_value IS 'The raw value, as the broker held it; null for a tombstone.';
COMMENT ON COLUMN audit.audit_quarantine.headers IS 'The record''s headers, name to text.';
COMMENT ON COLUMN audit.audit_quarantine.error_class IS 'The failure''s class name, never its message.';
COMMENT ON COLUMN audit.audit_quarantine.quarantined_at IS 'When the record was put aside.';

--rollback DROP TABLE audit.audit_quarantine;

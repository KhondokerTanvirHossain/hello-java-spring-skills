--liquibase formatted sql

--changeset elioo:{{date}}-create-raw-{{source_context}}-appointment-table context:single,tenancy
--comment: Raw copy of {{source_service}}.appointment (P52). One row per source row, kept current by the Debezium sink's upsert.
-- A stated exception to the table rules (GUIDE §10): a copy of another service's table, not this service's own. Its columns are
-- the allowlist's, each nullable but the key (a hard delete arrives as the key and __deleted only, R1), plus the four the
-- pipeline adds. No audit columns, and no soft delete of its own: deleted_at is the source's. patient_id is a keyed hash,
-- 64 hex characters, never the source's id. Written by the sink only; the service's login reads it and may delete a
-- removed tenant's rows.
CREATE TABLE raw.{{source_context}}_appointment (
    id               uuid NOT NULL,
    doctor_id        uuid,
    patient_id       character(64),
    starts_at        timestamp with time zone,
    status           character varying(32),
    created_at       timestamp with time zone,
    updated_at       timestamp with time zone,
    deleted_at       timestamp with time zone,
    __op             character(1),
    __source_ts_ms   bigint,
    __deleted        boolean NOT NULL DEFAULT false,
    __ingested_at    timestamp with time zone NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT {{source_context}}_appointment_pkey PRIMARY KEY (id)
);

CREATE TRIGGER {{source_context}}_appointment_touch_ingested_at
    BEFORE INSERT OR UPDATE ON raw.{{source_context}}_appointment
    FOR EACH ROW EXECUTE FUNCTION raw.touch_ingested_at();

-- The report refresh reads the rows ingested since its watermark.
CREATE INDEX idx_{{source_context}}_appointment_ingested_at ON raw.{{source_context}}_appointment (__ingested_at);

COMMENT ON TABLE  raw.{{source_context}}_appointment IS 'Raw copy of {{source_service}}.appointment (P52): one row per source row, upserted by the Debezium sink. A stated exception to the table rules: a copy, nullable columns, no audit columns.';
COMMENT ON COLUMN raw.{{source_context}}_appointment.id IS 'Primary key: the source row''s id.';
COMMENT ON COLUMN raw.{{source_context}}_appointment.doctor_id IS 'The doctor the appointment is with.';
COMMENT ON COLUMN raw.{{source_context}}_appointment.patient_id IS 'The patient, as a keyed hash (HMAC-SHA256, 64 lowercase hex characters); never the source''s id. PHI, hashed.';
COMMENT ON COLUMN raw.{{source_context}}_appointment.starts_at IS 'When the appointment starts.';
COMMENT ON COLUMN raw.{{source_context}}_appointment.status IS 'The appointment''s status, the source''s enum name.';
COMMENT ON COLUMN raw.{{source_context}}_appointment.created_at IS 'When the source row was created.';
COMMENT ON COLUMN raw.{{source_context}}_appointment.updated_at IS 'When the source row last changed.';
COMMENT ON COLUMN raw.{{source_context}}_appointment.deleted_at IS 'The source''s soft-delete timestamp; NULL = live.';
COMMENT ON COLUMN raw.{{source_context}}_appointment.__op IS 'Debezium operation of the last change: c create, u update, d delete, r snapshot read.';
COMMENT ON COLUMN raw.{{source_context}}_appointment.__source_ts_ms IS 'When the source database committed the last change, in epoch milliseconds.';
COMMENT ON COLUMN raw.{{source_context}}_appointment.__deleted IS 'True once the source row was hard-deleted; the other columns keep their last values (R1).';
COMMENT ON COLUMN raw.{{source_context}}_appointment.__ingested_at IS 'When this row was last written here, set by raw.touch_ingested_at(); the refresh reads by it (R12).';

-- The sink writes raw tables through raw_owner, a role that cannot create one: the migrator makes the table,
-- hands it over, and takes the schema privilege back. Postgres wants CREATE on the schema for the new owner.
GRANT CREATE ON SCHEMA raw TO raw_owner;
ALTER TABLE raw.{{source_context}}_appointment OWNER TO raw_owner;
REVOKE CREATE ON SCHEMA raw FROM raw_owner;
GRANT SELECT, DELETE ON raw.{{source_context}}_appointment TO app_analytics;
GRANT SELECT, INSERT, UPDATE ON raw.{{source_context}}_appointment TO sink_analytics;

--rollback DROP TABLE raw.{{source_context}}_appointment;

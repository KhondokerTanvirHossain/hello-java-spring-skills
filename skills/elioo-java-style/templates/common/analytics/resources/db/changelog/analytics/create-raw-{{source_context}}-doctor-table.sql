--liquibase formatted sql

--changeset elioo:{{date}}-create-raw-{{source_context}}-doctor-table context:single,tenancy
--comment: Raw copy of {{source_service}}.doctor (P52). One row per source row, kept current by the Debezium sink's upsert.
-- A stated exception to the table rules (GUIDE §10): a copy of another service's table. The same shape rules as the
-- appointment copy. The sink has a topic for every table of the allowlist and cannot create a table, so each one has its own.
CREATE TABLE raw.{{source_context}}_doctor (
    id               uuid NOT NULL,
    specialty        character varying(64),
    created_at       timestamp with time zone,
    updated_at       timestamp with time zone,
    deleted_at       timestamp with time zone,
    __op             character(1),
    __source_ts_ms   bigint,
    __deleted        boolean NOT NULL DEFAULT false,
    __ingested_at    timestamp with time zone NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT {{source_context}}_doctor_pkey PRIMARY KEY (id)
);

CREATE TRIGGER {{source_context}}_doctor_touch_ingested_at
    BEFORE INSERT OR UPDATE ON raw.{{source_context}}_doctor
    FOR EACH ROW EXECUTE FUNCTION raw.touch_ingested_at();

-- The report refresh reads the rows ingested since its watermark.
CREATE INDEX idx_{{source_context}}_doctor_ingested_at ON raw.{{source_context}}_doctor (__ingested_at);

COMMENT ON TABLE  raw.{{source_context}}_doctor IS 'Raw copy of {{source_service}}.doctor (P52): one row per source row, upserted by the Debezium sink. A stated exception to the table rules: a copy, nullable columns, no audit columns.';
COMMENT ON COLUMN raw.{{source_context}}_doctor.id IS 'Primary key: the source row''s id.';
COMMENT ON COLUMN raw.{{source_context}}_doctor.specialty IS 'The doctor''s specialty.';
COMMENT ON COLUMN raw.{{source_context}}_doctor.created_at IS 'When the source row was created.';
COMMENT ON COLUMN raw.{{source_context}}_doctor.updated_at IS 'When the source row last changed.';
COMMENT ON COLUMN raw.{{source_context}}_doctor.deleted_at IS 'The source''s soft-delete timestamp; NULL = live.';
COMMENT ON COLUMN raw.{{source_context}}_doctor.__op IS 'Debezium operation of the last change: c create, u update, d delete, r snapshot read.';
COMMENT ON COLUMN raw.{{source_context}}_doctor.__source_ts_ms IS 'When the source database committed the last change, in epoch milliseconds.';
COMMENT ON COLUMN raw.{{source_context}}_doctor.__deleted IS 'True once the source row was hard-deleted; the other columns keep their last values (R1).';
COMMENT ON COLUMN raw.{{source_context}}_doctor.__ingested_at IS 'When this row was last written here, set by raw.touch_ingested_at(); the refresh reads by it (R12).';

-- The sink writes raw tables through raw_owner, a role that cannot create one: the migrator makes the table,
-- hands it over, and takes the schema privilege back. Postgres wants CREATE on the schema for the new owner.
GRANT CREATE ON SCHEMA raw TO raw_owner;
ALTER TABLE raw.{{source_context}}_doctor OWNER TO raw_owner;
REVOKE CREATE ON SCHEMA raw FROM raw_owner;
GRANT SELECT, DELETE ON raw.{{source_context}}_doctor TO app_analytics;
GRANT SELECT, INSERT, UPDATE ON raw.{{source_context}}_doctor TO sink_analytics;

--rollback DROP TABLE raw.{{source_context}}_doctor;

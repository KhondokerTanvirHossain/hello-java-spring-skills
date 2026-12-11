--liquibase formatted sql

--changeset elioo:{{date}}-create-raw-{{source_context}}-cdc-heartbeat-table context:single,tenancy
--comment: Raw copy of the source's platform.cdc_heartbeat (P52, R7). The row's beat_at is the pipeline's freshness: the service's lag gauge reads it.
-- A stated exception to the table rules (GUIDE §10): a copy, with the heartbeat's own key, the database alias (main for the
-- source's own database). A heartbeat row belongs to the database, not to a tenant: under tenancy its tenant_id is null
-- and only the all-tenants marker reads it.
CREATE TABLE raw.{{source_context}}_cdc_heartbeat (
    id               character varying(32) NOT NULL,
    beat_at          timestamp with time zone,
    __op             character(1),
    __source_ts_ms   bigint,
    __deleted        boolean NOT NULL DEFAULT false,
    __ingested_at    timestamp with time zone NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT {{source_context}}_cdc_heartbeat_pkey PRIMARY KEY (id)
);

CREATE TRIGGER {{source_context}}_cdc_heartbeat_touch_ingested_at
    BEFORE INSERT OR UPDATE ON raw.{{source_context}}_cdc_heartbeat
    FOR EACH ROW EXECUTE FUNCTION raw.touch_ingested_at();

-- The report refresh reads the rows ingested since its watermark.
CREATE INDEX idx_{{source_context}}_cdc_heartbeat_ingested_at ON raw.{{source_context}}_cdc_heartbeat (__ingested_at);

COMMENT ON TABLE  raw.{{source_context}}_cdc_heartbeat IS 'Raw copy of the source''s platform.cdc_heartbeat (P52, R7): one row per source database; its beat_at is the pipeline''s freshness. A stated exception to the table rules: a copy, no audit columns.';
COMMENT ON COLUMN raw.{{source_context}}_cdc_heartbeat.id IS 'Primary key: the source database''s alias, main for the service''s own database.';
COMMENT ON COLUMN raw.{{source_context}}_cdc_heartbeat.beat_at IS 'When the connector last updated the heartbeat row at the source.';
COMMENT ON COLUMN raw.{{source_context}}_cdc_heartbeat.__op IS 'Debezium operation of the last change: c create, u update, d delete, r snapshot read.';
COMMENT ON COLUMN raw.{{source_context}}_cdc_heartbeat.__source_ts_ms IS 'When the source database committed the last change, in epoch milliseconds.';
COMMENT ON COLUMN raw.{{source_context}}_cdc_heartbeat.__deleted IS 'True once the source row was hard-deleted; the other columns keep their last values (R1).';
COMMENT ON COLUMN raw.{{source_context}}_cdc_heartbeat.__ingested_at IS 'When this row was last written here, set by raw.touch_ingested_at(); the refresh reads by it (R12).';

-- The sink writes raw tables through raw_owner, a role that cannot create one: the migrator makes the table,
-- hands it over, and takes the schema privilege back. Postgres wants CREATE on the schema for the new owner.
GRANT CREATE ON SCHEMA raw TO raw_owner;
ALTER TABLE raw.{{source_context}}_cdc_heartbeat OWNER TO raw_owner;
REVOKE CREATE ON SCHEMA raw FROM raw_owner;
GRANT SELECT, DELETE ON raw.{{source_context}}_cdc_heartbeat TO app_analytics;
GRANT SELECT, INSERT, UPDATE ON raw.{{source_context}}_cdc_heartbeat TO sink_analytics;

--rollback DROP TABLE raw.{{source_context}}_cdc_heartbeat;

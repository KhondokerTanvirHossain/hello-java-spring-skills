--liquibase formatted sql

--changeset elioo:2026-11-21-create-raw-and-report-schemas context:single,tenancy splitStatements:false
--comment: The analytics database's two schemas (P52, R11, R12). raw holds the copies of the source services' tables, written by the Debezium sink; report holds what the service computes from them.
-- Both are owned by the migrator, the login that runs this changelog (init-analytics.sql). A plain CREATE SCHEMA, not
-- IF NOT EXISTS (GUIDE §10, D12): the analytics database starts empty.
--   raw     the sink and the service's login use it; the sink writes to it.
--   report  only the service's login uses it.
-- raw.touch_ingested_at() stamps every raw row the sink inserts or updates, so the report refresh finds the rows that
-- changed since its last run (R12).
CREATE SCHEMA raw;
CREATE SCHEMA report;

GRANT USAGE ON SCHEMA raw TO raw_owner, sink_analytics, app_analytics;
GRANT USAGE ON SCHEMA report TO app_analytics;

COMMENT ON SCHEMA raw IS 'Copies of the source services'' allowlisted tables, one table per source table (raw.<context>_<table>), written by the Debezium sink only.';
COMMENT ON SCHEMA report IS 'What the analytics service computes from raw, refreshed incrementally.';

CREATE FUNCTION raw.touch_ingested_at() RETURNS trigger
    LANGUAGE plpgsql
AS $$
BEGIN
    NEW.__ingested_at = clock_timestamp();
    RETURN NEW;
END;
$$;

COMMENT ON FUNCTION raw.touch_ingested_at() IS 'Trigger function: sets __ingested_at to the moment the row is written, whatever the writer sent (R12).';

--rollback DROP FUNCTION raw.touch_ingested_at();
--rollback DROP SCHEMA report;
--rollback DROP SCHEMA raw;

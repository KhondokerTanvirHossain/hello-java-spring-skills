--liquibase formatted sql

--changeset elioo:2026-12-09-create-platform-schema
--comment: The platform schema, which holds what belongs to the database rather than to a context. The one place CREATE SCHEMA IF NOT EXISTS is allowed (GUIDE §10).
CREATE SCHEMA IF NOT EXISTS platform;

--rollback DROP SCHEMA IF EXISTS platform;

--changeset elioo:2026-12-09-create-cdc-heartbeat-table
--comment: CDC heartbeat (P52). One row per database; Debezium updates beat_at every 30 s so an idle table never pins the slot's WAL, and the row's replication lag is the pipeline's freshness.
-- A stated exception to the table rules (GUIDE §10): no UUID id and no audit columns. The id is the database alias,
-- and the row is written by the connector's heartbeat query, never by the application.
CREATE TABLE platform.cdc_heartbeat (
    id         character varying(32)    NOT NULL,
    beat_at    timestamp with time zone NOT NULL,
    tenant_id  character varying(32),
    CONSTRAINT cdc_heartbeat_pkey PRIMARY KEY (id)
);

COMMENT ON TABLE  platform.cdc_heartbeat           IS 'One row per database; the CDC connector updates beat_at every 30 s (P52). A stated exception to the table rules: no audit columns, no soft delete.';
COMMENT ON COLUMN platform.cdc_heartbeat.id        IS 'The database alias, main for the service''s own database. A stated exception to the table rules: not a UUID.';
COMMENT ON COLUMN platform.cdc_heartbeat.beat_at   IS 'When the connector last updated the row; its lag behind now is the pipeline''s delay.';
COMMENT ON COLUMN platform.cdc_heartbeat.tenant_id IS 'The tenant a row belongs to, null for the database''s own row; the row-level security policy of a tenancy service reads it.';

--rollback DROP TABLE platform.cdc_heartbeat;

--liquibase formatted sql

--changeset elioo:{{date}}-enable-row-level-security context:tenancy
--comment: Tenancy for the analytics database (P52, R11): a tenant column on every raw and report table, and forced row-level security on all of them. Runs only in the Liquibase context tenancy (ANALYTICS_MODE=tenancy).
-- Run it before the first row arrives: a table that has rows cannot take the NOT NULL tenant column.
--   tenant_id   NOT NULL and the first key column on every table that holds tenants' rows. The one exception is the
--               heartbeat copy: its rows belong to the database, so its tenant_id is nullable and its key stays (id).
--   app_reads   the service's login sees a row when app.tenant is the row's tenant, or * (the all-tenants marker, set
--               only by kit code for the admin route and the refresh job; a slug can never be *). With no app.tenant set,
--               nothing matches. refresh_state has no tenant column: only * reaches it.
--   sink_writes the sink's login reads and writes every raw row; the sink is trusted to carry the tenant the SMT set.
-- FORCE applies the policies to the owners too (raw_owner, and the sink as its member; the migrator for report).
ALTER TABLE raw.{{source_context}}_appointment
    ADD COLUMN tenant_id character varying(32) NOT NULL,
    DROP CONSTRAINT {{source_context}}_appointment_pkey,
    ADD CONSTRAINT {{source_context}}_appointment_pkey PRIMARY KEY (tenant_id, id);
ALTER TABLE raw.{{source_context}}_doctor
    ADD COLUMN tenant_id character varying(32) NOT NULL,
    DROP CONSTRAINT {{source_context}}_doctor_pkey,
    ADD CONSTRAINT {{source_context}}_doctor_pkey PRIMARY KEY (tenant_id, id);
ALTER TABLE raw.{{source_context}}_cdc_heartbeat
    ADD COLUMN tenant_id character varying(32);
ALTER TABLE report.appointments_per_doctor_day
    ADD COLUMN tenant_id character varying(32) NOT NULL,
    DROP CONSTRAINT appointments_per_doctor_day_pkey,
    ADD CONSTRAINT appointments_per_doctor_day_pkey PRIMARY KEY (tenant_id, day, doctor_id);
ALTER TABLE report.appointments_per_doctor_day_src
    ADD COLUMN tenant_id character varying(32) NOT NULL,
    DROP CONSTRAINT appointments_per_doctor_day_src_pkey,
    ADD CONSTRAINT appointments_per_doctor_day_src_pkey PRIMARY KEY (tenant_id, id);

COMMENT ON COLUMN raw.{{source_context}}_appointment.tenant_id IS 'The tenant the row belongs to, set by the connector''s TenantId transform from the source schema (t_north_east becomes north-east).';
COMMENT ON COLUMN raw.{{source_context}}_doctor.tenant_id IS 'The tenant the row belongs to, set by the connector''s TenantId transform from the source schema.';
COMMENT ON COLUMN raw.{{source_context}}_cdc_heartbeat.tenant_id IS 'Null: a heartbeat row belongs to the source database, not to a tenant; only the all-tenants marker reads it.';
COMMENT ON COLUMN report.appointments_per_doctor_day.tenant_id IS 'The tenant the row belongs to.';
COMMENT ON COLUMN report.appointments_per_doctor_day_src.tenant_id IS 'The tenant the counted appointment belongs to.';

ALTER TABLE raw.{{source_context}}_appointment ENABLE ROW LEVEL SECURITY;
ALTER TABLE raw.{{source_context}}_appointment FORCE ROW LEVEL SECURITY;
ALTER TABLE raw.{{source_context}}_doctor ENABLE ROW LEVEL SECURITY;
ALTER TABLE raw.{{source_context}}_doctor FORCE ROW LEVEL SECURITY;
ALTER TABLE raw.{{source_context}}_cdc_heartbeat ENABLE ROW LEVEL SECURITY;
ALTER TABLE raw.{{source_context}}_cdc_heartbeat FORCE ROW LEVEL SECURITY;
ALTER TABLE report.appointments_per_doctor_day ENABLE ROW LEVEL SECURITY;
ALTER TABLE report.appointments_per_doctor_day FORCE ROW LEVEL SECURITY;
ALTER TABLE report.appointments_per_doctor_day_src ENABLE ROW LEVEL SECURITY;
ALTER TABLE report.appointments_per_doctor_day_src FORCE ROW LEVEL SECURITY;
ALTER TABLE report.refresh_state ENABLE ROW LEVEL SECURITY;
ALTER TABLE report.refresh_state FORCE ROW LEVEL SECURITY;

CREATE POLICY app_reads ON raw.{{source_context}}_appointment TO app_analytics
    USING (current_setting('app.tenant', true) IN (tenant_id, '*'))
    WITH CHECK (current_setting('app.tenant', true) IN (tenant_id, '*'));
CREATE POLICY app_reads ON raw.{{source_context}}_doctor TO app_analytics
    USING (current_setting('app.tenant', true) IN (tenant_id, '*'))
    WITH CHECK (current_setting('app.tenant', true) IN (tenant_id, '*'));
CREATE POLICY app_reads ON raw.{{source_context}}_cdc_heartbeat TO app_analytics
    USING (current_setting('app.tenant', true) IN (tenant_id, '*'))
    WITH CHECK (current_setting('app.tenant', true) IN (tenant_id, '*'));
CREATE POLICY app_reads ON report.appointments_per_doctor_day TO app_analytics
    USING (current_setting('app.tenant', true) IN (tenant_id, '*'))
    WITH CHECK (current_setting('app.tenant', true) IN (tenant_id, '*'));
CREATE POLICY app_reads ON report.appointments_per_doctor_day_src TO app_analytics
    USING (current_setting('app.tenant', true) IN (tenant_id, '*'))
    WITH CHECK (current_setting('app.tenant', true) IN (tenant_id, '*'));
CREATE POLICY app_reads ON report.refresh_state TO app_analytics
    USING (current_setting('app.tenant', true) = '*')
    WITH CHECK (current_setting('app.tenant', true) = '*');

CREATE POLICY sink_writes ON raw.{{source_context}}_appointment TO sink_analytics USING (true) WITH CHECK (true);
CREATE POLICY sink_writes ON raw.{{source_context}}_doctor TO sink_analytics USING (true) WITH CHECK (true);
CREATE POLICY sink_writes ON raw.{{source_context}}_cdc_heartbeat TO sink_analytics USING (true) WITH CHECK (true);

--rollback DROP POLICY sink_writes ON raw.{{source_context}}_cdc_heartbeat;
--rollback DROP POLICY sink_writes ON raw.{{source_context}}_doctor;
--rollback DROP POLICY sink_writes ON raw.{{source_context}}_appointment;
--rollback DROP POLICY app_reads ON report.refresh_state;
--rollback DROP POLICY app_reads ON report.appointments_per_doctor_day_src;
--rollback DROP POLICY app_reads ON report.appointments_per_doctor_day;
--rollback DROP POLICY app_reads ON raw.{{source_context}}_cdc_heartbeat;
--rollback DROP POLICY app_reads ON raw.{{source_context}}_doctor;
--rollback DROP POLICY app_reads ON raw.{{source_context}}_appointment;
--rollback ALTER TABLE report.refresh_state NO FORCE ROW LEVEL SECURITY;
--rollback ALTER TABLE report.refresh_state DISABLE ROW LEVEL SECURITY;
--rollback ALTER TABLE report.appointments_per_doctor_day_src NO FORCE ROW LEVEL SECURITY;
--rollback ALTER TABLE report.appointments_per_doctor_day_src DISABLE ROW LEVEL SECURITY;
--rollback ALTER TABLE report.appointments_per_doctor_day NO FORCE ROW LEVEL SECURITY;
--rollback ALTER TABLE report.appointments_per_doctor_day DISABLE ROW LEVEL SECURITY;
--rollback ALTER TABLE raw.{{source_context}}_cdc_heartbeat NO FORCE ROW LEVEL SECURITY;
--rollback ALTER TABLE raw.{{source_context}}_cdc_heartbeat DISABLE ROW LEVEL SECURITY;
--rollback ALTER TABLE raw.{{source_context}}_doctor NO FORCE ROW LEVEL SECURITY;
--rollback ALTER TABLE raw.{{source_context}}_doctor DISABLE ROW LEVEL SECURITY;
--rollback ALTER TABLE raw.{{source_context}}_appointment NO FORCE ROW LEVEL SECURITY;
--rollback ALTER TABLE raw.{{source_context}}_appointment DISABLE ROW LEVEL SECURITY;
--rollback ALTER TABLE report.appointments_per_doctor_day_src DROP CONSTRAINT appointments_per_doctor_day_src_pkey, DROP COLUMN tenant_id, ADD CONSTRAINT appointments_per_doctor_day_src_pkey PRIMARY KEY (id);
--rollback ALTER TABLE report.appointments_per_doctor_day DROP CONSTRAINT appointments_per_doctor_day_pkey, DROP COLUMN tenant_id, ADD CONSTRAINT appointments_per_doctor_day_pkey PRIMARY KEY (day, doctor_id);
--rollback ALTER TABLE raw.{{source_context}}_cdc_heartbeat DROP COLUMN tenant_id;
--rollback ALTER TABLE raw.{{source_context}}_doctor DROP CONSTRAINT {{source_context}}_doctor_pkey, DROP COLUMN tenant_id, ADD CONSTRAINT {{source_context}}_doctor_pkey PRIMARY KEY (id);
--rollback ALTER TABLE raw.{{source_context}}_appointment DROP CONSTRAINT {{source_context}}_appointment_pkey, DROP COLUMN tenant_id, ADD CONSTRAINT {{source_context}}_appointment_pkey PRIMARY KEY (id);

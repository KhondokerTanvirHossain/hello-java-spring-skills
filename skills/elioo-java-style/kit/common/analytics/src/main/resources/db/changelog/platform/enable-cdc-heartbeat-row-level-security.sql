--liquibase formatted sql

--changeset elioo:2026-12-09-enable-cdc-heartbeat-row-level-security context:tenancy
--comment: Row-level security on the heartbeat of a tenancy service (P52, R7, R11). Included from the tenancy platform master only; a single-tenant service never enables it, or the CDC login's update would find no row.
ALTER TABLE platform.cdc_heartbeat ENABLE ROW LEVEL SECURITY;

CREATE POLICY cdc_heartbeat_tenant ON platform.cdc_heartbeat
    USING (current_setting('app.tenant', true) IN (tenant_id, '*'));

COMMENT ON POLICY cdc_heartbeat_tenant ON platform.cdc_heartbeat IS 'A tenant sees its own rows; * is the all-tenants marker only kit code sets. The CDC login has its own policy (cdc_heartbeat_<service>), added by the migrator.';

--rollback DROP POLICY cdc_heartbeat_tenant ON platform.cdc_heartbeat;
--rollback ALTER TABLE platform.cdc_heartbeat DISABLE ROW LEVEL SECURITY;

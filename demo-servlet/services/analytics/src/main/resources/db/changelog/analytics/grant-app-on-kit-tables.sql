--liquibase formatted sql

--changeset elioo:2026-11-21-grant-app-on-kit-tables context:single,tenancy
--comment: What the service's login may touch in the kit's own schema (P52). The migrator owns analytics and its tables, and app_analytics owns nothing, so the kit's idempotency table needs an explicit grant.
-- The analytics routes only read, so no key is ever claimed here; the kit's expiry job still deletes from the table every interval
-- and the integration base empties it between tests, hence DELETE and TRUNCATE. INSERT and UPDATE stay for the kit's idempotency
-- store, which a later write route would use.
GRANT USAGE ON SCHEMA analytics TO app_analytics;
GRANT SELECT, INSERT, UPDATE, DELETE, TRUNCATE ON analytics.idempotency_key TO app_analytics;

--rollback REVOKE SELECT, INSERT, UPDATE, DELETE, TRUNCATE ON analytics.idempotency_key FROM app_analytics;
--rollback REVOKE USAGE ON SCHEMA analytics FROM app_analytics;

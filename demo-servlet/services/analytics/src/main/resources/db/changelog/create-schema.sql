--liquibase formatted sql

--changeset elioo:2026-11-21-create-schema
--comment: The service's schema. Every table names it (analytics.<table>), so it must exist before the first table.
-- IF NOT EXISTS only here: a schema has no shape to drift, and whoever provisions the database
-- may create it ahead of the app (GUIDE §10). Applied once; never edited.
CREATE SCHEMA IF NOT EXISTS analytics;

COMMENT ON SCHEMA analytics IS 'FILL: what this service stores.';

--rollback DROP SCHEMA analytics;

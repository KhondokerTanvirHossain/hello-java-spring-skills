--liquibase formatted sql

--changeset elioo:2026-12-08-create-registry-schema
--comment: The tenant registry's schema. Every table names it (registry.<table>), so it must exist before the first table.
-- IF NOT EXISTS only here: a schema has no shape to drift, and whoever provisions the database may
-- create it ahead of the app (GUIDE §10). Applied once; never edited.
CREATE SCHEMA IF NOT EXISTS registry;

COMMENT ON SCHEMA registry IS 'The tenant registry''s own data: each tenant''s record, its lifecycle steps and history, and the outbox of its events (P51, GUIDE §18).';

--rollback DROP SCHEMA registry;

--liquibase formatted sql

--changeset elioo:2026-11-30-create-schema
--comment: The service's schema. Every table names it (appointment.<table>), so it must exist before the first table.
-- IF NOT EXISTS only here: a schema has no shape to drift, and whoever provisions the database
-- may create it ahead of the app (GUIDE §10). Applied once; never edited.
CREATE SCHEMA IF NOT EXISTS appointment;

COMMENT ON SCHEMA appointment IS 'Patients, doctors and the appointments patients ask doctors for.';

--rollback DROP SCHEMA appointment;

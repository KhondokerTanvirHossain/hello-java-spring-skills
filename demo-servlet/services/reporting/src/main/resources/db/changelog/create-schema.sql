--liquibase formatted sql

--changeset elioo:2026-12-05-create-schema
--comment: The service's schema. Every table names it (reporting.<table>), so it must exist before the first table.
-- IF NOT EXISTS only here: a schema has no shape to drift, and whoever provisions the database
-- may create it ahead of the app (GUIDE §10). Applied once; never edited.
CREATE SCHEMA IF NOT EXISTS reporting;

COMMENT ON SCHEMA reporting IS 'Copies of other services'' data (appointment_view) and the reports read from them.';

--rollback DROP SCHEMA reporting;

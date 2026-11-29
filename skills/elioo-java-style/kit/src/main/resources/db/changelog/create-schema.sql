--liquibase formatted sql

--changeset elioo:{{date}}-create-schema
--comment: The service's schema. Every table names it ({{schema}}.<table>), so it must exist before the first table.
-- IF NOT EXISTS only here: a schema has no shape to drift, and whoever provisions the database
-- may create it ahead of the app (GUIDE §10). Applied once; never edited.
CREATE SCHEMA IF NOT EXISTS {{schema}};

COMMENT ON SCHEMA {{schema}} IS 'FILL: what this service stores.';

--rollback DROP SCHEMA {{schema}};

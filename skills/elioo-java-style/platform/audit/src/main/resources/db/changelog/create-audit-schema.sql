--liquibase formatted sql

--changeset elioo:2026-12-06-create-audit-schema
--comment: The audit service's schema. Every table names it (audit.<table>), so it must exist before the first table.
-- IF NOT EXISTS only here: a schema has no shape to drift, and whoever provisions the database may
-- create it ahead of the app (GUIDE §10). Applied once; never edited.
CREATE SCHEMA IF NOT EXISTS audit;

COMMENT ON SCHEMA audit IS 'The audit trail of every audited service, and the gateway''s activity records (GUIDE §17).';

--rollback DROP SCHEMA audit;

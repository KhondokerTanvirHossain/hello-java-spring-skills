--liquibase formatted sql

--changeset elioo:2026-12-09-create-platform-schema
--comment: The platform schema, which holds what belongs to the database rather than to a context. The one place CREATE SCHEMA IF NOT EXISTS is allowed (GUIDE §10). Included only by a service without a platform master: with tenancy the DBA creates the schema, and the migrator holds no CREATE on the database.
CREATE SCHEMA IF NOT EXISTS platform;

--rollback DROP SCHEMA IF EXISTS platform;

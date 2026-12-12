--liquibase formatted sql

--changeset elioo:2026-12-13-comment-schema
--comment: The schema's comment says what the service stores. create-schema.sql left the kit's placeholder in it, and an
--         applied changeset is never edited (GUIDE §10), so this one replaces it.
COMMENT ON SCHEMA analytics IS 'The kit''s tables of the analytics service (idempotency keys, outbox). The copied rows are in raw, the reports in report.';

--rollback COMMENT ON SCHEMA analytics IS NULL;

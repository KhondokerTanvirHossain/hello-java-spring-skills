--liquibase formatted sql

--changeset elioo:2026-12-13-comment-schema
--comment: The schema's comment says what the service stores. create-schema.sql left the kit's placeholder in it, and an
--         applied changeset is never edited (GUIDE §10), so this one replaces it.
COMMENT ON SCHEMA appointment IS 'Patients, doctors and the appointments patients ask doctors for.';

--rollback COMMENT ON SCHEMA appointment IS NULL;

--liquibase formatted sql

--changeset elioo:2026-12-05-add-appointment-version-column
--comment: The publish counter of an appointment (P50, GUIDE §16): appointment publishes appointment.appointment.v1, and
--         each event carries the row's version after its change. Existing rows start at 1.
ALTER TABLE appointment.appointment ADD COLUMN version bigint NOT NULL DEFAULT 1;

COMMENT ON COLUMN appointment.appointment.version IS 'Publish counter (P50): 1 at insert, +1 with every change; the version of the last event.';

--rollback ALTER TABLE appointment.appointment DROP COLUMN version;

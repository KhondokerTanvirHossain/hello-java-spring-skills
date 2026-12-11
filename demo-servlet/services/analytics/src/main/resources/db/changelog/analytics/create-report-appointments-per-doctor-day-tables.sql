--liquibase formatted sql

--changeset elioo:2026-11-21-create-report-appointments-per-doctor-day-tables context:single,tenancy
--comment: The appointments-per-doctor-day report and what its incremental refresh keeps (P52, R12).
-- A stated exception to the table rules (GUIDE §10): derived tables the service rebuilds from raw, so no UUID id of their
-- own, no audit columns and no soft delete. Owned by the migrator; the service's login reads and writes them.
--   appointments_per_doctor_day      the report: one row per doctor and UTC day that has an appointment.
--   appointments_per_doctor_day_src  which (doctor, day) each counted source row was counted in, so a reschedule moves
--                                    the count instead of adding one.
--   refresh_state                    how far each report has read raw (its watermark).
CREATE TABLE report.appointments_per_doctor_day (
    day           date                     NOT NULL,
    doctor_id     uuid                     NOT NULL,
    appointments  integer                  NOT NULL,
    refreshed_at  timestamp with time zone NOT NULL,
    CONSTRAINT appointments_per_doctor_day_pkey PRIMARY KEY (day, doctor_id),
    -- The refresh writes the new count, then deletes the pairs that reached 0.
    CONSTRAINT appointments_per_doctor_day_appointments_chk CHECK (appointments >= 0)
);

CREATE TABLE report.appointments_per_doctor_day_src (
    id         uuid NOT NULL,
    doctor_id  uuid NOT NULL,
    day        date NOT NULL,
    CONSTRAINT appointments_per_doctor_day_src_pkey PRIMARY KEY (id)
);

-- The refresh looks up the sources of an affected (doctor, day).
CREATE INDEX idx_appointments_per_doctor_day_src_pair ON report.appointments_per_doctor_day_src (doctor_id, day);

CREATE TABLE report.refresh_state (
    report     text                     NOT NULL,
    watermark  timestamp with time zone NOT NULL,
    CONSTRAINT refresh_state_pkey PRIMARY KEY (report)
);

COMMENT ON TABLE  report.appointments_per_doctor_day              IS 'Appointments per doctor and UTC day (P52): the report, refreshed incrementally from raw. A stated exception to the table rules: derived, rebuilt from raw.';
COMMENT ON COLUMN report.appointments_per_doctor_day.day          IS 'The UTC date of the appointments'' start.';
COMMENT ON COLUMN report.appointments_per_doctor_day.doctor_id    IS 'The doctor.';
COMMENT ON COLUMN report.appointments_per_doctor_day.appointments IS 'How many live appointments, not cancelled or declined, the doctor has that day.';
COMMENT ON COLUMN report.appointments_per_doctor_day.refreshed_at IS 'When the refresh last wrote this row.';

COMMENT ON TABLE  report.appointments_per_doctor_day_src           IS 'The appointments counted in the report and the (doctor, day) each was counted in (R12), so a reschedule moves the count. A stated exception to the table rules: derived.';
COMMENT ON COLUMN report.appointments_per_doctor_day_src.id        IS 'The source appointment''s id (raw primary key).';
COMMENT ON COLUMN report.appointments_per_doctor_day_src.doctor_id IS 'The doctor the appointment was counted for.';
COMMENT ON COLUMN report.appointments_per_doctor_day_src.day       IS 'The UTC day the appointment was counted in.';

COMMENT ON TABLE  report.refresh_state           IS 'One row per report: how far its refresh has read raw (R12). A stated exception to the table rules: bookkeeping, not data.';
COMMENT ON COLUMN report.refresh_state.report    IS 'The report''s name, as in its URL.';
COMMENT ON COLUMN report.refresh_state.watermark IS 'The newest __ingested_at the last refresh read; the next one re-reads from two minutes before it.';

GRANT SELECT, INSERT, UPDATE, DELETE ON report.appointments_per_doctor_day TO app_analytics;
GRANT SELECT, INSERT, UPDATE, DELETE ON report.appointments_per_doctor_day_src TO app_analytics;
GRANT SELECT, INSERT, UPDATE, DELETE ON report.refresh_state TO app_analytics;

--rollback DROP TABLE report.refresh_state;
--rollback DROP TABLE report.appointments_per_doctor_day_src;
--rollback DROP TABLE report.appointments_per_doctor_day;

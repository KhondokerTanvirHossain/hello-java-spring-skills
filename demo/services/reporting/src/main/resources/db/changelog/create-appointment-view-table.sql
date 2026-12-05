--liquibase formatted sql

--changeset elioo:2026-12-05-create-appointment-view-table
--comment: This service's copy of appointment.appointment.v1 (P50, GUIDE §16), kept by AppointmentChangeListener. The daily counts per doctor are read from it.
-- A stated exception to the table rules (GUIDE §10): the owner's id as the key, no audit columns and no soft delete.
-- A row is written only by the listener's version-conditional upsert; DELETED marks it and clears the data,
-- and the tombstone removes it. No foreign key: the owner's rows live in its own service.
CREATE TABLE reporting.appointment_view (
    id              uuid        NOT NULL,
    doctor_id       uuid,
    patient_id      uuid,
    starts_at       timestamptz,
    status          varchar(16),
    source_version  bigint      NOT NULL,
    deleted         boolean     NOT NULL DEFAULT false,
    CONSTRAINT appointment_view_pkey PRIMARY KEY (id),
    -- A live row has every data column; a deleted one has none (AppointmentView.create applies it in code).
    CONSTRAINT appointment_view_data_chk CHECK (deleted OR (doctor_id IS NOT NULL AND patient_id IS NOT NULL
        AND starts_at IS NOT NULL AND status IS NOT NULL))
);

-- The daily counts read the live copies by start time.
CREATE INDEX idx_appointment_view_starts ON reporting.appointment_view (starts_at) WHERE NOT deleted;

COMMENT ON TABLE reporting.appointment_view IS 'This service''s copy of appointment.appointment.v1 (P50): the fields it reads, at the version of the last event. A stated exception to the table rules: the owner''s id as key, no audit columns, deleted marks a DELETED event.';
COMMENT ON COLUMN reporting.appointment_view.id IS 'The appointment''s id in the appointment service, the event key. A stated exception to the table rules.';
COMMENT ON COLUMN reporting.appointment_view.doctor_id IS 'The doctor it is addressed to, the counts'' grouping; null once deleted. A stated exception to the table rules.';
COMMENT ON COLUMN reporting.appointment_view.patient_id IS 'The patient who owns it; null once deleted. A stated exception to the table rules.';
COMMENT ON COLUMN reporting.appointment_view.starts_at IS 'When it starts; its UTC day is the counts'' day. Null once deleted. A stated exception to the table rules.';
COMMENT ON COLUMN reporting.appointment_view.status IS 'The appointment''s status name (REQUESTED, CONFIRMED, DECLINED, CANCELLED); null once deleted. A stated exception to the table rules.';
COMMENT ON COLUMN reporting.appointment_view.source_version IS 'The version of the last event applied; an event at this version or older changes nothing. A stated exception to the table rules.';
COMMENT ON COLUMN reporting.appointment_view.deleted IS 'True after a DELETED event, until its tombstone removes the row. A stated exception to the table rules.';

--rollback DROP TABLE reporting.appointment_view;

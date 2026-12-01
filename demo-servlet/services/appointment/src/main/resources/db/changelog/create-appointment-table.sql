--liquibase formatted sql

--changeset elioo:2026-11-30-create-appointment-table
--comment: Appointment table. One row per request a patient sends a doctor, and what became of it.
--         Child of appointment.patient (owner, 1:N) and appointment.doctor (addressee, 1:N).
--
--   id          UUIDv7 the application assigns (decided: D10).
--   patient_id  FK -> appointment.patient(id): the owner (accepted: P21).
--   doctor_id   FK -> appointment.doctor(id): the doctor it is addressed to.
--   status      REQUESTED, CONFIRMED, DECLINED or CANCELLED (AppointmentStatus).
--   audit       created_*/updated_*: Spring Data auditing fills them; NOT NULL, no default (D11).
--   deleted_at  soft delete; NULL = live row.
--
-- Not mirrored here, because a CHECK cannot hold them: "starts in the future" depends on the time of
-- the request, and which status may follow which depends on the row's previous value. Both are the
-- domain's (Appointment, AppointmentStatus); the status change is guarded by a compare-and-set.
CREATE TABLE appointment.appointment (
    id          uuid                     NOT NULL,
    patient_id  uuid                     NOT NULL,
    doctor_id   uuid                     NOT NULL,
    starts_at   timestamp with time zone NOT NULL,
    reason      character varying(500),
    status      character varying(16)    NOT NULL,
    created_by  character varying(128)   NOT NULL,
    created_at  timestamp with time zone NOT NULL,
    updated_by  character varying(128)   NOT NULL,
    updated_at  timestamp with time zone NOT NULL,
    deleted_at  timestamp with time zone,
    CONSTRAINT appointment_pkey PRIMARY KEY (id),
    CONSTRAINT appointment_patient_id_fkey FOREIGN KEY (patient_id) REFERENCES appointment.patient (id),
    CONSTRAINT appointment_doctor_id_fkey FOREIGN KEY (doctor_id) REFERENCES appointment.doctor (id),
    CONSTRAINT appointment_status_chk CHECK (status IN ('REQUESTED', 'CONFIRMED', 'DECLINED', 'CANCELLED')),
    -- Appointment.request(): a blank reason is stored as none.
    CONSTRAINT appointment_reason_chk CHECK (reason IS NULL OR char_length(btrim(reason)) > 0)
);

-- A patient's appointments, latest first, live rows only.
CREATE INDEX idx_appointment_patient_starts
    ON appointment.appointment (patient_id, starts_at DESC)
    WHERE deleted_at IS NULL;

-- A doctor's appointments, latest first, live rows only.
CREATE INDEX idx_appointment_doctor_starts
    ON appointment.appointment (doctor_id, starts_at DESC)
    WHERE deleted_at IS NULL;

COMMENT ON TABLE  appointment.appointment            IS 'Appointment requests from patients to doctors, and their outcome.';
COMMENT ON COLUMN appointment.appointment.id         IS 'Primary key - UUIDv7 assigned by the application.';
COMMENT ON COLUMN appointment.appointment.patient_id IS 'Owning patient (FK -> appointment.patient.id).';
COMMENT ON COLUMN appointment.appointment.doctor_id  IS 'Doctor the request is addressed to (FK -> appointment.doctor.id).';
COMMENT ON COLUMN appointment.appointment.starts_at  IS 'When the appointment starts.';
COMMENT ON COLUMN appointment.appointment.reason     IS 'Why the patient wants to be seen; NULL when not given. PHI.';
COMMENT ON COLUMN appointment.appointment.status     IS 'AppointmentStatus enum name.';
COMMENT ON COLUMN appointment.appointment.created_by IS 'Who created the row (the caller''s subject, or system).';
COMMENT ON COLUMN appointment.appointment.created_at IS 'When the row was created.';
COMMENT ON COLUMN appointment.appointment.updated_by IS 'Who last changed the row.';
COMMENT ON COLUMN appointment.appointment.updated_at IS 'When the row last changed.';
COMMENT ON COLUMN appointment.appointment.deleted_at IS 'Soft-delete timestamp; NULL = live row.';

--rollback DROP TABLE appointment.appointment;

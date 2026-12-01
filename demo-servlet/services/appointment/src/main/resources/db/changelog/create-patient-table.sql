--liquibase formatted sql

--changeset elioo:2026-11-30-create-patient-table
--comment: Patient table. One live profile per verified caller (the token's subject), created by
--         the patient themselves.
--
--   id          UUIDv7 the application assigns (decided: D10).
--   user_id     the token's subject: an opaque id from the issuer (accepted: P30).
--   audit       created_*/updated_*: Spring Data auditing fills them; NOT NULL, no default (D11).
--   deleted_at  soft delete; NULL = live row.
--
-- One changeset per file; never edit this file once it has been applied (D12).
CREATE TABLE appointment.patient (
    id             uuid                     NOT NULL,
    user_id        character varying(128)   NOT NULL,
    full_name      character varying(120)   NOT NULL,
    date_of_birth  date                     NOT NULL,
    created_by     character varying(128)   NOT NULL,
    created_at     timestamp with time zone NOT NULL,
    updated_by     character varying(128)   NOT NULL,
    updated_at     timestamp with time zone NOT NULL,
    deleted_at     timestamp with time zone,
    CONSTRAINT patient_pkey PRIMARY KEY (id),
    -- Patient.register() and withProfile(): a name of 1 to 120 characters.
    CONSTRAINT patient_full_name_chk CHECK (char_length(btrim(full_name)) BETWEEN 1 AND 120)
);

-- One live profile per caller; a deleted profile does not block registering again.
CREATE UNIQUE INDEX patient_user_id_live_key
    ON appointment.patient (user_id)
    WHERE deleted_at IS NULL;

COMMENT ON TABLE  appointment.patient               IS 'A patient''s own profile, one live row per token subject.';
COMMENT ON COLUMN appointment.patient.id            IS 'Primary key - UUIDv7 assigned by the application.';
COMMENT ON COLUMN appointment.patient.user_id       IS 'The issuer''s subject of the patient''s token (opaque id).';
COMMENT ON COLUMN appointment.patient.full_name     IS 'Full name. PII.';
COMMENT ON COLUMN appointment.patient.date_of_birth IS 'Date of birth; not in the future. PII.';
COMMENT ON COLUMN appointment.patient.created_by    IS 'Who created the row (the caller''s subject, or system).';
COMMENT ON COLUMN appointment.patient.created_at    IS 'When the row was created.';
COMMENT ON COLUMN appointment.patient.updated_by    IS 'Who last changed the row.';
COMMENT ON COLUMN appointment.patient.updated_at    IS 'When the row last changed.';
COMMENT ON COLUMN appointment.patient.deleted_at    IS 'Soft-delete timestamp; NULL = live row.';

--rollback DROP TABLE appointment.patient;

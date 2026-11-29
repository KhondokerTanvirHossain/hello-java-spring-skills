--liquibase formatted sql

--changeset elioo:2026-11-30-create-doctor-table
--comment: Doctor table. One live profile per verified caller with the DOCTOR role, created by the
--         doctor; patients read live rows as the directory.
--
--   id          UUIDv7 the application assigns (decided: D10).
--   user_id     the token's subject: an opaque id from the issuer (accepted: P30).
--   audit       created_*/updated_*: Spring Data auditing fills them; NOT NULL, no default (D11).
--   deleted_at  soft delete; NULL = live row.
CREATE TABLE appointment.doctor (
    id          uuid                     NOT NULL,
    user_id     character varying(128)   NOT NULL,
    full_name   character varying(120)   NOT NULL,
    specialty   character varying(80)    NOT NULL,
    created_by  character varying(128)   NOT NULL,
    created_at  timestamp with time zone NOT NULL,
    updated_by  character varying(128)   NOT NULL,
    updated_at  timestamp with time zone NOT NULL,
    deleted_at  timestamp with time zone,
    CONSTRAINT doctor_pkey PRIMARY KEY (id),
    -- Doctor.register() and withProfile(): non-blank name and specialty.
    CONSTRAINT doctor_full_name_chk CHECK (char_length(btrim(full_name)) BETWEEN 1 AND 120),
    CONSTRAINT doctor_specialty_chk CHECK (char_length(btrim(specialty)) BETWEEN 1 AND 80)
);

-- One live profile per caller.
CREATE UNIQUE INDEX doctor_user_id_live_key
    ON appointment.doctor (user_id)
    WHERE deleted_at IS NULL;

-- The directory: live doctors by name, optionally one specialty.
CREATE INDEX idx_doctor_specialty_name
    ON appointment.doctor (specialty, full_name)
    WHERE deleted_at IS NULL;

COMMENT ON TABLE  appointment.doctor            IS 'A doctor''s profile and directory entry, one live row per token subject.';
COMMENT ON COLUMN appointment.doctor.id         IS 'Primary key - UUIDv7 assigned by the application.';
COMMENT ON COLUMN appointment.doctor.user_id    IS 'The issuer''s subject of the doctor''s token (opaque id).';
COMMENT ON COLUMN appointment.doctor.full_name  IS 'Full name, shown in the directory. PII.';
COMMENT ON COLUMN appointment.doctor.specialty  IS 'Specialty, shown in the directory.';
COMMENT ON COLUMN appointment.doctor.created_by IS 'Who created the row (the caller''s subject, or system).';
COMMENT ON COLUMN appointment.doctor.created_at IS 'When the row was created.';
COMMENT ON COLUMN appointment.doctor.updated_by IS 'Who last changed the row.';
COMMENT ON COLUMN appointment.doctor.updated_at IS 'When the row last changed.';
COMMENT ON COLUMN appointment.doctor.deleted_at IS 'Soft-delete timestamp; NULL = live row.';

--rollback DROP TABLE appointment.doctor;

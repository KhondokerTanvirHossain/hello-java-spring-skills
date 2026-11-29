--liquibase formatted sql

--changeset elioo:2026-11-21-create-patient-table
--comment: Sample fixture: the owner slice's table, the minimum the template slice needs.
CREATE TABLE meds.patient (
    id          uuid                   NOT NULL,
    identity    character varying(64)  NOT NULL,
    deleted_at  timestamp with time zone,
    CONSTRAINT patient_pkey PRIMARY KEY (id),
    CONSTRAINT patient_identity_key UNIQUE (identity)
);

--rollback DROP TABLE meds.patient;

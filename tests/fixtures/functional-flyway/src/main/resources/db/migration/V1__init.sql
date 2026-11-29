CREATE SCHEMA IF NOT EXISTS clinic;

CREATE TABLE IF NOT EXISTS clinic.patient (
    id          character varying(128) NOT NULL,
    full_name   character varying(255) NOT NULL,
    created_at  timestamp with time zone DEFAULT CURRENT_TIMESTAMP,
    deleted_at  timestamp with time zone,
    CONSTRAINT patient_pkey PRIMARY KEY (id)
);

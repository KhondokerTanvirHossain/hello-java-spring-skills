--liquibase formatted sql

--changeset elioo:2026-11-21-widen-raw-appointment-doctor-specialty context:single,tenancy
--comment: raw.appointment_doctor.specialty takes 80 characters, as its source column does (P52, GUIDE §10).
-- Widens a database whose create changeset made the column 64 characters (a service rendered before F95), where the
-- sink would stop at the first longer value; a no-op otherwise. Widening a character varying rewrites no row.
ALTER TABLE raw.appointment_doctor ALTER COLUMN specialty TYPE character varying(80);

--rollback ALTER TABLE raw.appointment_doctor ALTER COLUMN specialty TYPE character varying(64);

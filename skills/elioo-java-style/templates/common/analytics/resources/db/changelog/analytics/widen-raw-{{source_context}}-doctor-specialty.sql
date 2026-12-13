--liquibase formatted sql

--changeset elioo:{{date}}-widen-raw-{{source_context}}-doctor-specialty context:single,tenancy
--comment: raw.{{source_context}}_doctor.specialty takes 80 characters, as its source column does (P52, GUIDE §10).
-- Widens a database whose create changeset made the column 64 characters (a service rendered before F95), where the
-- sink would stop at the first longer value; a no-op otherwise. Widening a character varying rewrites no row.
ALTER TABLE raw.{{source_context}}_doctor ALTER COLUMN specialty TYPE character varying(80);

--rollback ALTER TABLE raw.{{source_context}}_doctor ALTER COLUMN specialty TYPE character varying(64);

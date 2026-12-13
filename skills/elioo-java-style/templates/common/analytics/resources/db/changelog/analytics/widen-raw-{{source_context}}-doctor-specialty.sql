--liquibase formatted sql

--changeset elioo:{{date}}-widen-raw-{{source_context}}-doctor-specialty context:single,tenancy
--comment: raw.{{source_context}}_doctor.specialty takes 80 characters, as its source column does (P52, GUIDE §10).
-- The create changeset first made the column 64 characters and was edited to 80 after databases had applied it (F95):
-- a database that applied the 64 keeps it until this changeset, and the sink would stop at the first longer value.
-- On a database the create changeset made at 80 it changes nothing. Widening a character varying rewrites no row.
ALTER TABLE raw.{{source_context}}_doctor ALTER COLUMN specialty TYPE character varying(80);

--rollback ALTER TABLE raw.{{source_context}}_doctor ALTER COLUMN specialty TYPE character varying(64);

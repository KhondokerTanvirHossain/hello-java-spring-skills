--liquibase formatted sql

--changeset elioo:{{date}}-create-{{ref-kebab}}-table
--comment: Reference data shared by every tenant (GUIDE §10, P51), applied once per database as the migrator. FILL: what it is read for.
-- A stated exception to the table rules (GUIDE §10): no audit columns, no soft delete and no tenant column; an import
-- job (ref_writer role) writes it, every tenant role reads it. The table names its schema: the one schema
-- an entity may name, as the tenant tables name none.
CREATE TABLE ref.{{ref_table}} (
    id      uuid NOT NULL,
    code    text NOT NULL,
    label   text NOT NULL,
    CONSTRAINT {{ref_table}}_pkey PRIMARY KEY (id),
    CONSTRAINT {{ref_table}}_code_key UNIQUE (code)
);

COMMENT ON TABLE ref.{{ref_table}} IS 'Reference data shared by every tenant (P51): written by an import job, read by every tenant. A stated exception to the table rules: no audit columns, no soft delete.';
COMMENT ON COLUMN ref.{{ref_table}}.id IS 'The row''s id, a UUID. A stated exception to the table rules.';
COMMENT ON COLUMN ref.{{ref_table}}.code IS 'The code callers look the row up by; unique.';
COMMENT ON COLUMN ref.{{ref_table}}.label IS 'FILL: meaning, the name a person sees.';

--rollback DROP TABLE ref.{{ref_table}};

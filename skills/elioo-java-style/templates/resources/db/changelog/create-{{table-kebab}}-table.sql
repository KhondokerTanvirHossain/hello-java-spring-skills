--liquibase formatted sql

--changeset elioo:{{date}}-create-{{table-kebab}}-table
--comment: {{Feature}} table. FILL: one row per what; who creates it. Child of {{schema}}.{{owner_table}} (1:N).
--
--   id                  UUIDv7 the application assigns (decided: D10).
--   {{owner_table}}_id  FK -> {{schema}}.{{owner_table}}(id).
--   audit               created_*/updated_*: Spring Data auditing fills them; NOT NULL, no default (D11).
--   deleted_at          soft delete; NULL = live row.
--
-- One changeset per file; never edit this file once it has been applied. No IF NOT EXISTS: a
-- table that already exists in another shape must fail here, not be recorded as applied (D12).
CREATE TABLE {{schema}}.{{table}} (
    id                  uuid                   NOT NULL,
    {{owner_table}}_id  uuid                   NOT NULL,
    type                character varying(32)  NOT NULL,
    value               numeric(10, 2)         NOT NULL,   -- one line per column
    created_by          character varying(128) NOT NULL,
    created_at          timestamp with time zone NOT NULL,
    updated_by          character varying(128) NOT NULL,
    updated_at          timestamp with time zone NOT NULL,
    deleted_at          timestamp with time zone,
    CONSTRAINT {{table}}_pkey PRIMARY KEY (id),
    CONSTRAINT {{table}}_{{owner_table}}_id_fkey FOREIGN KEY ({{owner_table}}_id)
        REFERENCES {{schema}}.{{owner_table}} (id),
    -- The rule {{Feature}}.create() applies in code, enforced here too.
    CONSTRAINT {{table}}_value_chk CHECK (value > 0)
);

-- A {{owner}}'s records of one type, newest first, live rows only.
CREATE INDEX idx_{{table}}_{{owner_table}}_type_created
    ON {{schema}}.{{table}} ({{owner_table}}_id, type, created_at DESC)
    WHERE deleted_at IS NULL;

COMMENT ON TABLE  {{schema}}.{{table}}                     IS 'FILL: what the table holds.';
COMMENT ON COLUMN {{schema}}.{{table}}.id                  IS 'Primary key - UUIDv7 assigned by the application.';
COMMENT ON COLUMN {{schema}}.{{table}}.{{owner_table}}_id  IS 'Owning {{owner}} (FK -> {{schema}}.{{owner_table}}.id).';
COMMENT ON COLUMN {{schema}}.{{table}}.type                IS '{{Feature}}Type enum name.';
COMMENT ON COLUMN {{schema}}.{{table}}.value               IS 'FILL: meaning and unit; mark PHI. if it is.';
COMMENT ON COLUMN {{schema}}.{{table}}.created_by          IS 'Who created the row (the caller''s subject, or system).';
COMMENT ON COLUMN {{schema}}.{{table}}.created_at          IS 'When the row was created.';
COMMENT ON COLUMN {{schema}}.{{table}}.updated_by          IS 'Who last changed the row.';
COMMENT ON COLUMN {{schema}}.{{table}}.updated_at          IS 'When the row last changed.';
COMMENT ON COLUMN {{schema}}.{{table}}.deleted_at          IS 'Soft-delete timestamp; NULL = live row.';

--rollback DROP TABLE {{schema}}.{{table}};

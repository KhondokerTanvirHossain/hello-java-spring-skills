-- {{Feature}} table.
--
-- FILL: one row per what; who creates it.
-- Child of {{schema}}.{{owner_table}} (1:N).
--
--   id                  application-generated UUID stored as VARCHAR(128) (Persistable<String>).
--   {{owner_table}}_id  FK -> {{schema}}.{{owner_table}}(id).
--   audit               created_at/created_by, updated_at/updated_by.
--   deleted_at          soft delete; NULL = live row.
--
-- A new file per change; never edit this file once it has been applied.

CREATE TABLE IF NOT EXISTS {{schema}}.{{table}} (
    id                  character varying(128) NOT NULL,
    {{owner_table}}_id  character varying(128) NOT NULL,
    type                character varying(32)  NOT NULL,
    value               numeric(10, 2)         NOT NULL,   -- one line per column
    created_by          character varying(128) DEFAULT 'System'::character varying,
    created_at          timestamp with time zone DEFAULT CURRENT_TIMESTAMP,
    updated_by          character varying(128),
    updated_at          timestamp with time zone,
    deleted_at          timestamp with time zone,
    CONSTRAINT {{table}}_pkey PRIMARY KEY (id),
    CONSTRAINT {{table}}_{{owner_table}}_id_fkey FOREIGN KEY ({{owner_table}}_id)
        REFERENCES {{schema}}.{{owner_table}} (id),
    -- The rule {{Feature}}.hasValidValue() enforces in code, enforced here too.
    CONSTRAINT {{table}}_value_chk CHECK (value > 0)
);

-- A {{owner}}'s records of one type, newest first, live rows only.
CREATE INDEX IF NOT EXISTS idx_{{table}}_{{owner_table}}_type_created
    ON {{schema}}.{{table}} ({{owner_table}}_id, type, created_at DESC)
    WHERE deleted_at IS NULL;

COMMENT ON TABLE  {{schema}}.{{table}}                     IS 'FILL: what the table holds.';
COMMENT ON COLUMN {{schema}}.{{table}}.id                  IS 'Primary key - application-generated UUID.';
COMMENT ON COLUMN {{schema}}.{{table}}.{{owner_table}}_id  IS 'Owning {{owner}} (FK -> {{schema}}.{{owner_table}}.id).';
COMMENT ON COLUMN {{schema}}.{{table}}.type                IS '{{Feature}}Type enum name.';
COMMENT ON COLUMN {{schema}}.{{table}}.value               IS 'FILL: meaning and unit; mark PHI. if it is.';
COMMENT ON COLUMN {{schema}}.{{table}}.created_by          IS 'Who created the row.';
COMMENT ON COLUMN {{schema}}.{{table}}.created_at          IS 'When the row was created.';
COMMENT ON COLUMN {{schema}}.{{table}}.updated_by          IS 'Who last changed the row.';
COMMENT ON COLUMN {{schema}}.{{table}}.updated_at          IS 'When the row last changed.';
COMMENT ON COLUMN {{schema}}.{{table}}.deleted_at          IS 'Soft-delete timestamp; NULL = live row.';

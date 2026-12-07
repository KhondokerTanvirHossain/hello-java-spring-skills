--liquibase formatted sql

--changeset elioo:{{date}}-create-{{source-kebab}}-view-table
--comment: This service's copy of {{sourceTopic}} (P50, GUIDE §16), kept by {{Source}}ChangeListener. FILL: what this service reads it for.
-- A stated exception to the table rules (GUIDE §10): the owner's id as the key, no audit columns and no soft delete.
-- A row is written only by the listener's version-conditional upsert; DELETED marks it and clears the data,
-- and the tombstone removes it. No foreign key: the owner's rows live in its own service.
CREATE TABLE {{schema}}.{{source_table}}_view (
    id                  uuid        NOT NULL,
    {{owner_table}}_id  uuid,
    type                text,                  -- one line per column the copy keeps, nullable
    source_version      bigint      NOT NULL,
    deleted             boolean     NOT NULL DEFAULT false,
    CONSTRAINT {{source_table}}_view_pkey PRIMARY KEY (id),
    -- A live row has every data column; a deleted one has none ({{Source}}View.create applies it in code).
    CONSTRAINT {{source_table}}_view_data_chk CHECK (deleted OR ({{owner_table}}_id IS NOT NULL AND type IS NOT NULL))
);

COMMENT ON TABLE {{schema}}.{{source_table}}_view IS 'This service''s copy of {{sourceTopic}} (P50): the fields it reads, at the version of the last event. A stated exception to the table rules: the owner''s id as key, no audit columns, deleted marks a DELETED event.';
COMMENT ON COLUMN {{schema}}.{{source_table}}_view.id IS 'The {{Source}}''s id in its owner''s service, the event key. A stated exception to the table rules.';
COMMENT ON COLUMN {{schema}}.{{source_table}}_view.{{owner_table}}_id IS 'The {{owner}} it belongs to; null once deleted. A stated exception to the table rules.';
COMMENT ON COLUMN {{schema}}.{{source_table}}_view.type IS 'FILL: meaning; null once deleted. A stated exception to the table rules.';
COMMENT ON COLUMN {{schema}}.{{source_table}}_view.source_version IS 'The version of the last event applied; an event at this version or older changes nothing. A stated exception to the table rules.';
COMMENT ON COLUMN {{schema}}.{{source_table}}_view.deleted IS 'True after a DELETED event, until its tombstone removes the row. A stated exception to the table rules.';

--rollback DROP TABLE {{schema}}.{{source_table}}_view;

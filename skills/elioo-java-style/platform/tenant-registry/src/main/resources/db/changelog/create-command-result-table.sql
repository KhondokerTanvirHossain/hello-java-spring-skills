--liquibase formatted sql

--changeset elioo:2026-12-08-create-command-result-table
--comment: What each service answered to a tenant command (an export or an audit removal), read from platform.tenant-command-result.v1 (P51, R4).
-- A stated exception to the table rules (GUIDE §10): the key is (command, service, context); a repeated answer
-- replaces the first.
CREATE TABLE registry.command_result (
    command_id  uuid        NOT NULL,
    service     text        NOT NULL CHECK (service ~ '^[a-z][a-z0-9-]{0,62}$'),
    context     text        NOT NULL CHECK (context ~ '^([a-z][a-z0-9_]{0,24})?$'),
    tenant_id   text        NOT NULL REFERENCES registry.tenant (id),
    kind        text        NOT NULL CHECK (kind IN ('export', 'remove-audit')),
    status      text        NOT NULL CHECK (status IN ('succeeded', 'failed')),
    location    text,
    sha256      text        CHECK (sha256 IS NULL OR sha256 ~ '^[0-9a-f]{64}$'),
    bytes       bigint      CHECK (bytes IS NULL OR bytes >= 0),
    error       text,
    reported_at timestamptz NOT NULL,
    PRIMARY KEY (command_id, service, context)
);

CREATE INDEX idx_command_result_tenant ON registry.command_result (tenant_id, kind);

COMMENT ON TABLE registry.command_result IS 'The answers to the registry''s tenant commands (P51). A stated exception to the table rules: a repeated answer replaces the first.';
COMMENT ON COLUMN registry.command_result.command_id IS 'The command''s id (UUIDv7); each attempt of a step sends a new one.';
COMMENT ON COLUMN registry.command_result.service IS 'The service that answered.';
COMMENT ON COLUMN registry.command_result.context IS 'The bounded context the answer is for; empty for an answer that has none.';
COMMENT ON COLUMN registry.command_result.tenant_id IS 'The tenant the command was about.';
COMMENT ON COLUMN registry.command_result.kind IS 'export or remove-audit.';
COMMENT ON COLUMN registry.command_result.status IS 'succeeded or failed.';
COMMENT ON COLUMN registry.command_result.location IS 'Where an export was written (s3://... or file:/...); null for a removal or a failure.';
COMMENT ON COLUMN registry.command_result.sha256 IS 'The export file''s SHA-256, in hex.';
COMMENT ON COLUMN registry.command_result.bytes IS 'The export file''s size in bytes.';
COMMENT ON COLUMN registry.command_result.error IS 'Why a failed command failed; never holds a secret.';
COMMENT ON COLUMN registry.command_result.reported_at IS 'When the service made the answer (its own clock).';

--rollback DROP TABLE registry.command_result;

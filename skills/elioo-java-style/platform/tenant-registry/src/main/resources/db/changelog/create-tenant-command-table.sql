--liquibase formatted sql

--changeset elioo:2026-12-13-create-tenant-command-table
--comment: Every command the registry sent (an export or an audit removal), so an answer counts only for the tenant and the kind its command was about (P51, R4).
-- A stated exception to the table rules (GUIDE §10): the key is the command's id, and a row is written once, in the
-- transaction that puts the command in the outbox, and never changed.
CREATE TABLE registry.tenant_command (
    command_id uuid        PRIMARY KEY,
    tenant_id  text        NOT NULL REFERENCES registry.tenant (id),
    kind       text        NOT NULL CHECK (kind IN ('export', 'remove-audit')),
    sent_at    timestamptz NOT NULL
);

CREATE INDEX idx_tenant_command_tenant ON registry.tenant_command (tenant_id);

COMMENT ON TABLE registry.tenant_command IS 'The commands the registry sent to the services (P51, R4). A stated exception to the table rules: a row is written once and never changed.';
COMMENT ON COLUMN registry.tenant_command.command_id IS 'The command''s id (UUIDv7); each attempt of a step sends a new one.';
COMMENT ON COLUMN registry.tenant_command.tenant_id IS 'The tenant the command is about; an answer that names another tenant is refused.';
COMMENT ON COLUMN registry.tenant_command.kind IS 'export or remove-audit; an answer of another kind is refused.';
COMMENT ON COLUMN registry.tenant_command.sent_at IS 'When the registry wrote the command to its outbox.';

-- The commands the steps are waiting for when this table arrives (their step's detail holds them): their answers still
-- count. An older attempt's command is not in a step's detail, and its answers never counted.
INSERT INTO registry.tenant_command (command_id, tenant_id, kind, sent_at)
SELECT CAST(detail ->> 'commandId' AS uuid), tenant_id,
       CASE WHEN step = 'export' THEN 'export' ELSE 'remove-audit' END,
       COALESCE(CAST(detail ->> 'sentAt' AS timestamptz), attempt_started_at, now())
  FROM registry.tenant_step
 WHERE process = 'offboard' AND detail ->> 'commandId' IS NOT NULL
ON CONFLICT (command_id) DO NOTHING;

-- The service's own user writes a command and reads it; it never changes or deletes one.
GRANT SELECT, INSERT ON registry.tenant_command TO "${runtimeUser}";

--rollback DROP TABLE registry.tenant_command;

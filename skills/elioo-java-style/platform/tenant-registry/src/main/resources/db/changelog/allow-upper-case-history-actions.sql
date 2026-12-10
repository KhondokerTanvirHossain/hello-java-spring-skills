--liquibase formatted sql

--changeset elioo:2026-12-09-allow-upper-case-history-actions
--comment: A history action may be written in upper case (CREDENTIAL_ISSUED, FIRST_ADMIN_PASSWORD_RESET), as the credential hand-over records it (P51, R13).
-- The first changeset allowed lower case only; the hand-over's two actions are named in upper case in the plan. Nothing
-- stored changes: the new rule admits everything the old one did.
ALTER TABLE registry.tenant_history DROP CONSTRAINT tenant_history_action_check;
ALTER TABLE registry.tenant_history ADD CONSTRAINT tenant_history_action_check CHECK (action ~ '^[A-Za-z][A-Za-z0-9._-]{0,60}$');

COMMENT ON COLUMN registry.tenant_history.action IS 'What was done, such as created, step.done, suspended, handed-over, CREDENTIAL_ISSUED.';

--rollback ALTER TABLE registry.tenant_history DROP CONSTRAINT tenant_history_action_check;
--rollback ALTER TABLE registry.tenant_history ADD CONSTRAINT tenant_history_action_check CHECK (action ~ '^[a-z][a-z0-9._-]{0,60}$');

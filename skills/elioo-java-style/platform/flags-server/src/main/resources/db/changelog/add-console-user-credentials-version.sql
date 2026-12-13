--liquibase formatted sql

--changeset elioo:2026-12-13-add-console-user-credentials-version
--comment: A session ends when its account's password is changed or reset, or the account is disabled (§6.2): the number moves on each of those, and a session signed in at an older number is signed out at its next request.
--
-- The session that changed its own password takes the new number, so only the account's other
-- sessions end. Enabling an account again does not move it: a session the disable ended stays ended.
-- One changeset per file; never edit this file once it has been applied.
ALTER TABLE flags.console_user ADD COLUMN credentials_version bigint NOT NULL DEFAULT 0;
COMMENT ON COLUMN flags.console_user.credentials_version IS 'Moves on each password change, reset and disable; a session signed in at an older value is ended.';

--rollback ALTER TABLE flags.console_user DROP COLUMN credentials_version;

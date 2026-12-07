--liquibase formatted sql

--changeset elioo:2026-12-04-constrain-console-user-username
--comment: Usernames (§6.2) are 3 to 64 characters, each a lower-case letter, a digit, '.', '_' or '-': the same pattern AccountService checks, so the page and the table refuse the same names.
--
-- One changeset per file; never edit this file once it has been applied.
ALTER TABLE flags.console_user DROP CONSTRAINT console_user_username_chk;
ALTER TABLE flags.console_user ADD CONSTRAINT console_user_username_chk CHECK (username ~ '^[a-z0-9._-]{3,64}$');

--rollback ALTER TABLE flags.console_user DROP CONSTRAINT console_user_username_chk;
--rollback ALTER TABLE flags.console_user ADD CONSTRAINT console_user_username_chk CHECK (username = lower(username) AND length(username) > 0);

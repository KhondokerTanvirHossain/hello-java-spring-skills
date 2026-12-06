--liquibase formatted sql

--changeset elioo:2026-12-04-create-console-user-table
--comment: Console accounts (§6.2): one named account per person, created by another console user or, on first start, the bootstrap admin.
--
--   id          UUIDv7 the application assigns (decided: D10).
--   username    lower case, unique; never reused, because an account is disabled, never deleted.
--   No deleted_at: an account is never deleted, so its audit history keeps a name that exists.
--
-- One changeset per file; never edit this file once it has been applied. No IF NOT EXISTS (D12).
CREATE TABLE flags.console_user (
    id                    uuid                     NOT NULL,
    username              character varying(100)   NOT NULL,
    password_hash         character varying(100)   NOT NULL,
    enabled               boolean                  NOT NULL,
    must_change_password  boolean                  NOT NULL,
    failed_attempts       integer                  NOT NULL,
    locked_until          timestamp with time zone,
    created_by            character varying(128)   NOT NULL,
    created_at            timestamp with time zone NOT NULL,
    CONSTRAINT console_user_pkey PRIMARY KEY (id),
    CONSTRAINT console_user_username_key UNIQUE (username),
    -- Usernames are stored lower case, so two people can never differ only by case.
    CONSTRAINT console_user_username_chk CHECK (username = lower(username) AND length(username) > 0),
    -- Only a bcrypt hash at cost 12 is ever stored, never a password.
    CONSTRAINT console_user_password_hash_chk CHECK (password_hash LIKE '$2_$12$%'),
    CONSTRAINT console_user_failed_attempts_chk CHECK (failed_attempts >= 0)
);

COMMENT ON TABLE  flags.console_user                      IS 'Console accounts: one per person; disabled, never deleted.';
COMMENT ON COLUMN flags.console_user.id                   IS 'Primary key - UUIDv7 assigned by the application.';
COMMENT ON COLUMN flags.console_user.username             IS 'The sign-in name, lower case; unique.';
COMMENT ON COLUMN flags.console_user.password_hash        IS 'bcrypt hash (cost 12) of the password; never the password itself.';
COMMENT ON COLUMN flags.console_user.enabled              IS 'false: the account cannot sign in (disabled, never deleted).';
COMMENT ON COLUMN flags.console_user.must_change_password IS 'true: the password is temporary and must be changed at the next sign-in.';
COMMENT ON COLUMN flags.console_user.failed_attempts      IS 'Failed sign-ins since the last success or lock.';
COMMENT ON COLUMN flags.console_user.locked_until         IS 'Locked until this time after too many failed sign-ins; NULL = not locked.';
COMMENT ON COLUMN flags.console_user.created_by           IS 'Who created the account (a console user, or system for the bootstrap admin).';
COMMENT ON COLUMN flags.console_user.created_at           IS 'When the account was created.';

--rollback DROP TABLE flags.console_user;

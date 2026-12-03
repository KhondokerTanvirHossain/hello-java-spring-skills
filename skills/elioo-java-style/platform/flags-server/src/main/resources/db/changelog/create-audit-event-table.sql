--liquibase formatted sql

--changeset elioo:2026-12-04-create-audit-event-table
--comment: The audit trail (§5.7): one row per change to a flag, a property or an account, and per sign-in, written in the change's own transaction.
--
--   id          UUIDv7 the application assigns (decided: D10).
--   before/after  the target's state as JSON; NULL when there is none (a create has no before).
--   The runtime user may only INSERT and SELECT here (grant-runtime-user.sql): no code path, and
--   not even a bug, can update or delete a row. Rows stay until a person archives them.
--
-- One changeset per file; never edit this file once it has been applied. No IF NOT EXISTS (D12).
CREATE TABLE flags.audit_event (
    id           uuid                     NOT NULL,
    at           timestamp with time zone NOT NULL,
    actor        character varying(128)   NOT NULL,
    actor_type   character varying(16)    NOT NULL,
    action       character varying(64)    NOT NULL,
    target_type  character varying(16)    NOT NULL,
    target       character varying(255)   NOT NULL,
    before       jsonb,
    after        jsonb,
    trace_id     character varying(64),
    CONSTRAINT audit_event_pkey PRIMARY KEY (id),
    CONSTRAINT audit_event_actor_type_chk CHECK (actor_type IN ('USER', 'REGISTRATION', 'SYSTEM')),
    CONSTRAINT audit_event_target_type_chk CHECK (target_type IN ('FEATURE', 'PROPERTY', 'GROUP', 'ACCOUNT', 'SIGN_IN'))
);

-- The audit page: newest first, filtered by target or by actor.
CREATE INDEX idx_audit_event_at ON flags.audit_event (at DESC);
CREATE INDEX idx_audit_event_target_at ON flags.audit_event (target, at DESC);
CREATE INDEX idx_audit_event_actor_at ON flags.audit_event (actor, at DESC);

COMMENT ON TABLE  flags.audit_event             IS 'The audit trail: insert and read only, never updated or deleted.';
COMMENT ON COLUMN flags.audit_event.id          IS 'Primary key - UUIDv7 assigned by the application.';
COMMENT ON COLUMN flags.audit_event.at          IS 'When it happened.';
COMMENT ON COLUMN flags.audit_event.actor       IS 'Who did it: a console username, registration:<service>, or system.';
COMMENT ON COLUMN flags.audit_event.actor_type  IS 'USER, REGISTRATION or SYSTEM.';
COMMENT ON COLUMN flags.audit_event.action      IS 'What was done (CREATE, ENABLE, UPDATE, SIGN_IN_FAILED, ...).';
COMMENT ON COLUMN flags.audit_event.target_type IS 'FEATURE, PROPERTY, GROUP, ACCOUNT or SIGN_IN.';
COMMENT ON COLUMN flags.audit_event.target      IS 'The feature uid, property name, group, or username acted on.';
COMMENT ON COLUMN flags.audit_event.before      IS 'The target''s state before, as JSON; NULL when none. Never a password or a hash.';
COMMENT ON COLUMN flags.audit_event.after       IS 'The target''s state after, as JSON; NULL when none. Never a password or a hash.';
COMMENT ON COLUMN flags.audit_event.trace_id    IS 'The request''s traceId, to find its log lines; NULL outside a request.';

--rollback DROP TABLE flags.audit_event;

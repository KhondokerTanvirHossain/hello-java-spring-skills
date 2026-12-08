--liquibase formatted sql

--changeset elioo:2026-12-08-create-tenant-step-table
--comment: Each step of a tenant's provisioning and offboarding, with its state, so a failed process resumes from the step that failed (P51, R12).
-- A stated exception to the table rules (GUIDE §10): the key is (tenant, process, step); the row is rewritten
-- as the step moves, and what happened is in tenant_history.
CREATE TABLE registry.tenant_step (
    tenant_id          text        NOT NULL REFERENCES registry.tenant (id),
    process            text        NOT NULL CHECK (process IN ('provision', 'offboard')),
    step               text        NOT NULL CHECK (step ~ '^[a-z][a-z0-9-]{0,40}$'),
    position           integer     NOT NULL CHECK (position >= 0),
    state              text        NOT NULL CHECK (state IN ('pending', 'running', 'waiting', 'done', 'failed', 'skipped')),
    attempt            integer     NOT NULL DEFAULT 0 CHECK (attempt >= 0),
    attempt_started_at timestamptz,
    finished_at        timestamptz,
    waiting_until      timestamptz,
    waiting_reason     text,
    error              text,
    detail             jsonb       CHECK (detail IS NULL OR jsonb_typeof(detail) = 'object'),
    PRIMARY KEY (tenant_id, process, step)
);

CREATE INDEX idx_tenant_step_open ON registry.tenant_step (tenant_id, process, position) WHERE state NOT IN ('done', 'skipped');

COMMENT ON TABLE registry.tenant_step IS 'The steps of a tenant''s two processes and where each stands (P51). A stated exception to the table rules: the row is rewritten as the step moves.';
COMMENT ON COLUMN registry.tenant_step.tenant_id IS 'The tenant the step belongs to.';
COMMENT ON COLUMN registry.tenant_step.process IS 'provision or offboard.';
COMMENT ON COLUMN registry.tenant_step.step IS 'The step''s name, such as identity, database, migrate, seed, activate.';
COMMENT ON COLUMN registry.tenant_step.position IS 'The step''s place in its process; steps run in this order.';
COMMENT ON COLUMN registry.tenant_step.state IS 'pending, running, waiting (for a report or the grace period), done, failed or skipped.';
COMMENT ON COLUMN registry.tenant_step.attempt IS 'How many times the step has started; a report counts only when it is newer than the current attempt.';
COMMENT ON COLUMN registry.tenant_step.attempt_started_at IS 'When the current attempt started.';
COMMENT ON COLUMN registry.tenant_step.finished_at IS 'When the step last reached done, failed or skipped.';
COMMENT ON COLUMN registry.tenant_step.waiting_until IS 'When a waiting step gives up or becomes due.';
COMMENT ON COLUMN registry.tenant_step.waiting_reason IS 'What a waiting step waits for.';
COMMENT ON COLUMN registry.tenant_step.error IS 'Why the step failed; never holds a secret.';
COMMENT ON COLUMN registry.tenant_step.detail IS 'What the step needs to resume, such as the commands it sent.';

--rollback DROP TABLE registry.tenant_step;

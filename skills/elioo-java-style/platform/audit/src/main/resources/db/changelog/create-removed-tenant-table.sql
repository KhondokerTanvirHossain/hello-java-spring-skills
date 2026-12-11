--liquibase formatted sql

--changeset elioo:2026-12-09-create-removed-tenant-table splitStatements:false rollbackSplitStatements:false
--comment: One row per tenant removed whole, written on every removal, streams or none (T§5.7, R7); and one lock per tenant shared by the removal and the tenant's appends.
-- A stated exception to the table rules (GUIDE §10): no audit columns, no soft delete, no UUIDv7 id. tenant_removal holds
-- a row per removed stream, so a tenant with only activity records (or nothing) left no trace there, and its later
-- records were stored. removed_tenant is the marker the ingest reads; like tenant_removal, only the owner's function
-- writes it, and the runtime user may only read it. The tenants already removed get their marker here.
--
-- audit.remove_tenant_streams is replaced (same signature, so its grants stay): it first takes the tenant's lock,
-- pg_advisory_xact_lock(hashtext('audit-tenant:' || slug)), which the ingest's append of a tenanted record takes too
-- before it reads the marker (AuditEventStore, ActivityStore). So a record either commits before the removal starts
-- (and is removed with the rest) or reads the marker after the removal committed (and is dropped): none slips in
-- between. A record of no tenant takes no lock.
--
-- The marker goes with the removal heads: a TRUNCATE of tenant_removal (the owner's, a reset) empties removed_tenant too,
-- so the two never disagree about which tenants were removed.
CREATE TABLE audit.removed_tenant (
    tenant_id  text        PRIMARY KEY CHECK (tenant_id ~ '^[a-z][a-z0-9-]{1,30}$'),
    removed_at timestamptz NOT NULL,
    command_id uuid        NOT NULL
);

COMMENT ON TABLE audit.removed_tenant IS 'One row per tenant whose audit was removed whole (T§5.7): a record of it is dropped by the ingest. A stated exception to the table rules: written once.';
COMMENT ON COLUMN audit.removed_tenant.tenant_id IS 'The removed tenant''s slug. A stated exception to the table rules.';
COMMENT ON COLUMN audit.removed_tenant.removed_at IS 'When it was first removed. A stated exception to the table rules.';
COMMENT ON COLUMN audit.removed_tenant.command_id IS 'The registry''s remove-audit command that first removed it. A stated exception to the table rules.';

GRANT SELECT ON audit.removed_tenant TO "${runtimeUser}";

INSERT INTO audit.removed_tenant (tenant_id, removed_at, command_id)
SELECT DISTINCT ON (tenant_id) tenant_id, removed_at, command_id FROM audit.tenant_removal ORDER BY tenant_id, removed_at;

CREATE FUNCTION audit.clear_removed_tenants() RETURNS trigger
LANGUAGE plpgsql
SET search_path = audit, pg_temp
AS $function$
BEGIN
    TRUNCATE audit.removed_tenant;
    RETURN NULL;
END
$function$;

REVOKE EXECUTE ON FUNCTION audit.clear_removed_tenants() FROM PUBLIC;
COMMENT ON FUNCTION audit.clear_removed_tenants() IS 'Empties removed_tenant when tenant_removal is truncated, so the markers never outlive the heads (a reset by the owner).';

CREATE TRIGGER tenant_removal_truncated AFTER TRUNCATE ON audit.tenant_removal
    FOR EACH STATEMENT EXECUTE FUNCTION audit.clear_removed_tenants();

CREATE OR REPLACE FUNCTION audit.remove_tenant_streams(p_tenant text, p_command uuid)
RETURNS TABLE(stream text, last_seq bigint, last_hash char(64))
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = audit, pg_temp
AS $function$
#variable_conflict use_column
DECLARE
    v_prefix text;
BEGIN
    IF p_tenant IS NULL OR p_tenant !~ '^[a-z][a-z0-9-]{1,30}$' THEN
        RAISE EXCEPTION 'not a tenant slug' USING ERRCODE = '22023';
    END IF;
    IF p_command IS NULL THEN
        RAISE EXCEPTION 'a command id is required' USING ERRCODE = '22023';
    END IF;
    v_prefix := p_tenant || '/';

    -- The tenant's lock, held to the end of the caller's transaction: an append of the tenant waits for the removal to
    -- commit and then reads the marker. Each statement below reads after the lock was taken.
    PERFORM pg_advisory_xact_lock(hashtext('audit-tenant:' || p_tenant));

    INSERT INTO audit.removed_tenant (tenant_id, removed_at, command_id)
    VALUES (p_tenant, now(), p_command)
    ON CONFLICT DO NOTHING;

    INSERT INTO audit.tenant_removal (tenant_id, stream, last_seq, last_hash, removed_at, command_id)
    SELECT p_tenant, h.stream, h.last_seq, h.last_hash, now(), p_command
    FROM audit.stream_head h
    WHERE left(h.stream, length(v_prefix)) = v_prefix
    ON CONFLICT DO NOTHING;

    DELETE FROM audit.audit_event e WHERE left(e.stream, length(v_prefix)) = v_prefix OR e.tenant_id = p_tenant;
    DELETE FROM audit.activity_record a WHERE a.tenant_id = p_tenant;
    DELETE FROM audit.audit_quarantine q WHERE q.tenant_id = p_tenant;
    DELETE FROM audit.chain_anchor c WHERE left(c.stream, length(v_prefix)) = v_prefix;
    DELETE FROM audit.stream_head h WHERE left(h.stream, length(v_prefix)) = v_prefix;

    RETURN QUERY
    SELECT r.stream, r.last_seq, r.last_hash FROM audit.tenant_removal r WHERE r.tenant_id = p_tenant ORDER BY r.stream;
END
$function$;

COMMENT ON FUNCTION audit.remove_tenant_streams(text, uuid) IS 'Removes every row and stream of one tenant under the tenant''s lock, marks the tenant in removed_tenant and records each removed head in tenant_removal; returns the heads (T§5.7). SECURITY DEFINER; the runtime user may execute it.';

--rollback CREATE OR REPLACE FUNCTION audit.remove_tenant_streams(p_tenant text, p_command uuid)
--rollback RETURNS TABLE(stream text, last_seq bigint, last_hash char(64))
--rollback LANGUAGE plpgsql
--rollback SECURITY DEFINER
--rollback SET search_path = audit, pg_temp
--rollback AS $function$
--rollback #variable_conflict use_column
--rollback DECLARE
--rollback     v_prefix text;
--rollback BEGIN
--rollback     IF p_tenant IS NULL OR p_tenant !~ '^[a-z][a-z0-9-]{1,30}$' THEN
--rollback         RAISE EXCEPTION 'not a tenant slug' USING ERRCODE = '22023';
--rollback     END IF;
--rollback     IF p_command IS NULL THEN
--rollback         RAISE EXCEPTION 'a command id is required' USING ERRCODE = '22023';
--rollback     END IF;
--rollback     v_prefix := p_tenant || '/';
--rollback     INSERT INTO audit.tenant_removal (tenant_id, stream, last_seq, last_hash, removed_at, command_id)
--rollback     SELECT p_tenant, h.stream, h.last_seq, h.last_hash, now(), p_command
--rollback     FROM audit.stream_head h
--rollback     WHERE left(h.stream, length(v_prefix)) = v_prefix
--rollback     ON CONFLICT DO NOTHING;
--rollback     DELETE FROM audit.audit_event e WHERE left(e.stream, length(v_prefix)) = v_prefix OR e.tenant_id = p_tenant;
--rollback     DELETE FROM audit.activity_record a WHERE a.tenant_id = p_tenant;
--rollback     DELETE FROM audit.audit_quarantine q WHERE q.tenant_id = p_tenant;
--rollback     DELETE FROM audit.chain_anchor c WHERE left(c.stream, length(v_prefix)) = v_prefix;
--rollback     DELETE FROM audit.stream_head h WHERE left(h.stream, length(v_prefix)) = v_prefix;
--rollback     RETURN QUERY
--rollback     SELECT r.stream, r.last_seq, r.last_hash FROM audit.tenant_removal r WHERE r.tenant_id = p_tenant ORDER BY r.stream;
--rollback END
--rollback $function$;
--rollback COMMENT ON FUNCTION audit.remove_tenant_streams(text, uuid) IS 'Removes every row and stream of one tenant and records each removed head in tenant_removal; returns the heads (T§5.7). SECURITY DEFINER; the runtime user may execute it.';
--rollback DROP TRIGGER tenant_removal_truncated ON audit.tenant_removal;
--rollback DROP FUNCTION audit.clear_removed_tenants();
--rollback DROP TABLE audit.removed_tenant;

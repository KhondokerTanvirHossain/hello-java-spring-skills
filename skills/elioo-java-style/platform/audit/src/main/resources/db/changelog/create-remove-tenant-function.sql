--liquibase formatted sql

--changeset elioo:2026-12-09-create-remove-tenant-function splitStatements:false
--comment: Removes a tenant's streams whole, as the owner, on the runtime user's call (T§5.7, R7); the only way a row leaves before retention.
-- SECURITY DEFINER: it runs with the owner's privileges, which can delete; the runtime user can only call it. The
-- search_path is fixed, so no object of the caller's can stand in for one of the schema's. It refuses anything that
-- is not a tenant slug: a null, an empty string or a pattern cannot widen the removal. The streams are chosen by their
-- first characters, never by LIKE, so no character of the slug is a wildcard. Each removed stream's head is written to
-- tenant_removal first (a second removal keeps the first one's), then the tenant's rows go, and the removed heads come back.
CREATE FUNCTION audit.remove_tenant_streams(p_tenant text, p_command uuid)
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

REVOKE EXECUTE ON FUNCTION audit.remove_tenant_streams(text, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION audit.remove_tenant_streams(text, uuid) TO "${runtimeUser}";
COMMENT ON FUNCTION audit.remove_tenant_streams(text, uuid) IS 'Removes every row and stream of one tenant and records each removed head in tenant_removal; returns the heads (T§5.7). SECURITY DEFINER; the runtime user may execute it.';

--rollback DROP FUNCTION audit.remove_tenant_streams(text, uuid);

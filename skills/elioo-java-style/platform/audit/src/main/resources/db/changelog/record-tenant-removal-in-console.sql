--liquibase formatted sql

--changeset elioo:2026-12-13-record-tenant-removal-in-console splitStatements:false rollbackSplitStatements:false
--comment: A removal writes its own TENANT_STREAMS_REMOVED row in the console stream, in the removal's own transaction, whoever calls it (GUIDE §17).
-- audit.remove_tenant_streams is replaced (same signature, so its grants stay). It used to leave the console row to its
-- Java caller (TenantRemoval), after the commit: a direct call with the runtime user's credentials removed a tenant's
-- trail and wrote no row at all. Now the function itself appends the row, last, before it returns: the removal and its
-- row commit together or not at all, and no caller can skip it.
--
-- The row is the one ConsoleAuditor writes, chained and hashed as AuditEventStore and ChainHash do, so the verifier
-- checks it like any other: hash = hex(SHA-256(prev_hash || canonical JSON)), the canonical JSON being CanonicalJson's
-- (keys sorted by code point, no whitespace, times in UTC with six fraction digits). to_json(text) escapes a string the
-- way CanonicalJson does (", \, \b \f \n \r \t, other characters below U+0020 as \u00xx, everything else literal), and
-- the query's keys are sorted COLLATE "C", which on UTF-8 is code-point order. The console head is taken FOR UPDATE, so a
-- console write of the service at the same moment loses its head (StreamForkedException) and tries again.
--
-- What the row says: action TENANT_STREAMS_REMOVED; actor db:<session_user>, the database login that called (the
-- runtime user for the registry's command, or whoever else holds a login that may call it), actor type SYSTEM; the
-- query holds the tenant, the command id and each removed head as head:<stream> = <seq>:<hash>. Its service_version is
-- "database": the row is the database's, not a release of the service.
CREATE OR REPLACE FUNCTION audit.remove_tenant_streams(p_tenant text, p_command uuid)
RETURNS TABLE(stream text, last_seq bigint, last_hash char(64))
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = audit, pg_temp
AS $function$
#variable_conflict use_column
DECLARE
    v_prefix     text;
    v_now        timestamptz;
    v_time       text;
    v_actor      text;
    v_audit_id   uuid;
    v_seq        bigint;
    v_prev       text;
    v_hash       text;
    v_after      jsonb;
    v_after_text text;
    v_canonical  text;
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

    -- The console row, last: the console head is held only for these few statements.
    v_now := now();
    v_time := to_char(v_now AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"');
    v_actor := 'db:' || session_user;
    -- A UUIDv7, as Ids.newId: the time in milliseconds in the first 48 bits, version 7, the rest random.
    v_audit_id := encode(set_bit(set_bit(overlay(uuid_send(gen_random_uuid())
            PLACING substring(int8send(floor(extract(epoch FROM clock_timestamp()) * 1000)::bigint) FROM 3)
            FROM 1 FOR 6), 52, 1), 53, 1), 'hex')::uuid;

    WITH pairs(k, v) AS (
        SELECT 'tenant', p_tenant
        UNION ALL
        SELECT 'commandId', p_command::text
        UNION ALL
        SELECT 'head:' || r.stream, r.last_seq::text || ':' || r.last_hash::text
        FROM audit.tenant_removal r
        WHERE r.tenant_id = p_tenant
    )
    SELECT jsonb_object_agg(pairs.k, pairs.v),
           '{' || string_agg(to_json(pairs.k)::text || ':' || to_json(pairs.v)::text, ',' ORDER BY pairs.k COLLATE "C") || '}'
    INTO v_after, v_after_text
    FROM pairs;

    INSERT INTO audit.stream_head (stream, last_seq, last_hash) VALUES ('console', 0, repeat('0', 64))
    ON CONFLICT DO NOTHING;
    SELECT h.last_seq + 1, h.last_hash::text INTO v_seq, v_prev
    FROM audit.stream_head h WHERE h.stream = 'console' FOR UPDATE;

    v_canonical := '{"action":"TENANT_STREAMS_REMOVED"'
        || ',"actor":' || to_json(v_actor)::text
        || ',"actor_roles":[]'
        || ',"actor_type":"SYSTEM"'
        || ',"audit_id":"' || v_audit_id::text || '"'
        || ',"changes":{"query":{"after":' || v_after_text || ',"before":null}}'
        || ',"client_request_id":null'
        || ',"entity_id":null'
        || ',"entity_type":"console"'
        || ',"occurred_at":"' || v_time || '"'
        || ',"purpose":null'
        || ',"received_at":"' || v_time || '"'
        || ',"seq":' || v_seq::text
        || ',"service":"audit"'
        || ',"service_version":"database"'
        || ',"stream":"console"'
        || ',"subject_id":null'
        || ',"trace_id":null}';
    v_hash := encode(sha256(convert_to(v_prev || v_canonical, 'UTF8')), 'hex');

    INSERT INTO audit.audit_dedupe (audit_id, received_at) VALUES (v_audit_id, v_now);
    INSERT INTO audit.audit_event (stream, seq, audit_id, service, service_version, entity_type, entity_id, subject_id,
        action, actor, actor_type, actor_roles, occurred_at, received_at, trace_id, client_request_id, changes, purpose,
        prev_hash, hash, tenant_id)
    VALUES ('console', v_seq, v_audit_id, 'audit', 'database', 'console', NULL, NULL,
        'TENANT_STREAMS_REMOVED', v_actor, 'SYSTEM', '{}', v_now, v_now, NULL, NULL,
        jsonb_build_object('query', jsonb_build_object('after', v_after, 'before', NULL)), NULL,
        v_prev, v_hash, NULL);
    UPDATE audit.stream_head h SET last_seq = v_seq, last_hash = v_hash WHERE h.stream = 'console';

    RETURN QUERY
    SELECT r.stream, r.last_seq, r.last_hash FROM audit.tenant_removal r WHERE r.tenant_id = p_tenant ORDER BY r.stream;
END
$function$;

COMMENT ON FUNCTION audit.remove_tenant_streams(text, uuid) IS 'Removes every row and stream of one tenant under the tenant''s lock, marks the tenant in removed_tenant, records each removed head in tenant_removal and writes a TENANT_STREAMS_REMOVED row to the console stream, all in the caller''s transaction; returns the heads (T§5.7). SECURITY DEFINER; the runtime user may execute it only with tenancy on.';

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
--rollback     PERFORM pg_advisory_xact_lock(hashtext('audit-tenant:' || p_tenant));
--rollback     INSERT INTO audit.removed_tenant (tenant_id, removed_at, command_id)
--rollback     VALUES (p_tenant, now(), p_command)
--rollback     ON CONFLICT DO NOTHING;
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
--rollback COMMENT ON FUNCTION audit.remove_tenant_streams(text, uuid) IS 'Removes every row and stream of one tenant under the tenant''s lock, marks the tenant in removed_tenant and records each removed head in tenant_removal; returns the heads (T§5.7). SECURITY DEFINER; the runtime user may execute it.';

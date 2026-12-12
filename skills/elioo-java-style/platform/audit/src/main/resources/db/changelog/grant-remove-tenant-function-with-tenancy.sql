--liquibase formatted sql

--changeset elioo:2026-12-13-grant-remove-tenant-function-with-tenancy runAlways:true runOnChange:true splitStatements:false
--comment: The runtime user may call audit.remove_tenant_streams only where tenancy is on (GUIDE §17): granted or revoked again at every migrate, from AUDIT_TENANCY_ENABLED.
-- ${tenancyEnabled} is the Liquibase parameter spring.liquibase.parameters.tenancyEnabled, read from AUDIT_TENANCY_ENABLED,
-- which the migrate Job must carry with the Deployment's value. create-remove-tenant-function.sql granted EXECUTE to
-- the runtime user unconditionally; this changeset runs at every migrate and makes the grant follow the switch, so a
-- service without tenancy cannot remove anything and one that turns tenancy on later gets it at its next migrate. A
-- value other than true (none set, a typo) revokes: the grant is never left on by mistake.
--
-- This corrects what grant-runtime-user.sql says ("nobody in the application can edit an audit row"): with tenancy on,
-- the runtime user can remove one tenant's rows whole, by this function only, which nothing else in its grants allows.
-- It cannot remove a row in secret: the function writes a TENANT_STREAMS_REMOVED row to the console stream in the
-- same transaction (actor db:<the calling login>, the tenant, the command id, each removed head), records the heads in
-- tenant_removal, and the verifier reports each removed stream as removed by that command, never as intact. The owner
-- (the migrate and retention runs) can, as ever, do anything; the digests are what catch the owner.
DO $grant$
BEGIN
    IF lower('${tenancyEnabled}') = 'true' THEN
        GRANT EXECUTE ON FUNCTION audit.remove_tenant_streams(text, uuid) TO "${runtimeUser}";
    ELSE
        REVOKE EXECUTE ON FUNCTION audit.remove_tenant_streams(text, uuid) FROM "${runtimeUser}";
    END IF;
END
$grant$;

--rollback GRANT EXECUTE ON FUNCTION audit.remove_tenant_streams(text, uuid) TO "${runtimeUser}";

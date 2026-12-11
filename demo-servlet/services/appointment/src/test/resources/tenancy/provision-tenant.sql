-- Provision one tenant for one service context (P51). The registry runs this as tenant_provisioner (or a
-- superuser) in the service's database, after bootstrap.sql. The caller substitutes four variables:
--
--   ${slug}     the tenant's slug, e.g. north-clinic (kept for the caller's own logging; the names below
--               are built from ${schema})
--   ${schema}   t_<slug> with each '-' turned into '_', e.g. t_north_clinic
--   ${context}  the service's context, e.g. meds
--   ${service}  the service, e.g. meds or health-record (the login is "app_${service}", quoted: it may hold a '-')
--
-- Roles are named ${schema}__${context}_rw and _ro. Both are NOLOGIN: the app login reaches them only
-- through SET ROLE, so GRANT ... WITH INHERIT FALSE, SET TRUE (Postgres 17). Re-running the script is safe.
--
-- The registry's DatabaseProvisioner is this script in code: a change here is a change there.

CREATE SCHEMA IF NOT EXISTS ${schema} AUTHORIZATION tenant_owner;

DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = '${schema}__${context}_rw') THEN
        CREATE ROLE ${schema}__${context}_rw NOLOGIN;
    END IF;
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = '${schema}__${context}_ro') THEN
        CREATE ROLE ${schema}__${context}_ro NOLOGIN;
    END IF;
END
$$;

GRANT USAGE ON SCHEMA ${schema} TO ${schema}__${context}_rw, ${schema}__${context}_ro;

-- A table the migrator creates later (as tenant_owner) needs no grant of its own.
ALTER DEFAULT PRIVILEGES FOR ROLE tenant_owner IN SCHEMA ${schema}
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO ${schema}__${context}_rw;
ALTER DEFAULT PRIVILEGES FOR ROLE tenant_owner IN SCHEMA ${schema}
    GRANT USAGE, SELECT ON SEQUENCES TO ${schema}__${context}_rw;
ALTER DEFAULT PRIVILEGES FOR ROLE tenant_owner IN SCHEMA ${schema}
    GRANT SELECT ON TABLES TO ${schema}__${context}_ro;

-- Inheriting: a tenant role reads ref and uses the platform tables whatever its schema.
GRANT ref_reader, tenant_platform TO ${schema}__${context}_rw, ${schema}__${context}_ro;

-- Set-only: the app login can switch to the roles, never act as them without doing so.
GRANT ${schema}__${context}_rw, ${schema}__${context}_ro TO "app_${service}" WITH INHERIT FALSE, SET TRUE;

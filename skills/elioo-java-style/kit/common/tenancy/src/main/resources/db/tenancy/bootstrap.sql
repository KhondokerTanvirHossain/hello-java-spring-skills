-- Tenancy bootstrap (P51). A DBA runs this once per database, as a superuser, before the first deploy; the
-- compose files and the kit's tests run it too. It is idempotent: a second run changes nothing.
--
--   Logins    app_{{service}}       the service at run time; reaches a tenant only through SET ROLE
--             migrator_{{service}}  the migrator; owns the schemas and the tables in them
--   Roles     tenant_owner     owns every tenant schema and creates its tables (granted to the migrator)
--             ref_writer       writes the shared ref schema
--             ref_reader       reads the shared ref schema (inherited by every tenant role)
--             tenant_platform  uses the platform schema (inherited by every tenant role)
--   Schemas   no_tenant  empty, granted to nobody: the app login's search_path, so a query outside a tenant
--                        transaction finds nothing
--             ref        reference data shared by every tenant, read-only for tenants
--             platform   the kit's own tables (outbox, idempotency keys)
--
-- The two logins are always quoted identifiers: a service's name may hold a '-' (health-record), which an unquoted
-- name may not. Write them quoted everywhere else too (ALTER ROLE "app_health-record" ...).
--
-- Passwords are set out of band (ALTER ROLE ... PASSWORD): none is written here. Roles are cluster-wide, the
-- schemas and the grants belong to the database this script runs in.

DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'app_{{service}}') THEN
        CREATE ROLE "app_{{service}}" LOGIN;
    END IF;
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'migrator_{{service}}') THEN
        CREATE ROLE "migrator_{{service}}" LOGIN;
    END IF;
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'tenant_owner') THEN
        CREATE ROLE tenant_owner NOLOGIN;
    END IF;
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'ref_writer') THEN
        CREATE ROLE ref_writer NOLOGIN;
    END IF;
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'ref_reader') THEN
        CREATE ROLE ref_reader NOLOGIN;
    END IF;
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'tenant_platform') THEN
        CREATE ROLE tenant_platform NOLOGIN;
    END IF;
END
$$;

-- The migrator creates tenant tables as tenant_owner (SET ROLE), so each table is owned by it.
GRANT tenant_owner TO "migrator_{{service}}";

CREATE SCHEMA IF NOT EXISTS no_tenant AUTHORIZATION "migrator_{{service}}";
CREATE SCHEMA IF NOT EXISTS ref AUTHORIZATION "migrator_{{service}}";
CREATE SCHEMA IF NOT EXISTS platform AUTHORIZATION "migrator_{{service}}";

-- ref: tenant roles read it through ref_reader; platform routes read it through the app login itself.
GRANT USAGE ON SCHEMA ref TO ref_reader, ref_writer;
ALTER DEFAULT PRIVILEGES FOR ROLE "migrator_{{service}}" IN SCHEMA ref GRANT SELECT ON TABLES TO ref_reader;
ALTER DEFAULT PRIVILEGES FOR ROLE "migrator_{{service}}" IN SCHEMA ref
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO ref_writer;
GRANT ref_reader TO "app_{{service}}";

-- platform: tenant roles reach the kit's tables through tenant_platform, the relay and the cleanup jobs
-- through the app login.
GRANT USAGE ON SCHEMA platform TO tenant_platform, "app_{{service}}";

-- The names below belong to this database, so the statements are built with it.
DO $$
BEGIN
    EXECUTE format('ALTER ROLE "app_{{service}}" IN DATABASE %I SET search_path = no_tenant', current_database());
    EXECUTE format('GRANT CONNECT ON DATABASE %I TO "app_{{service}}", "migrator_{{service}}"', current_database());
END
$$;

REVOKE CREATE ON SCHEMA public FROM PUBLIC;

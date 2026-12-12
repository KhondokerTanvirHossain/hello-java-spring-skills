-- The registry's login in a bounded context's database: tenant_provisioner. Run in every database that holds a
-- bounded context, in production and locally (compose, the demos, the integration tests) alike, as a superuser, after
-- the tenancy bootstrap.sql (plan 1) has made tenant_owner, ref_reader and tenant_platform there. It is idempotent.
--
-- How to run it (psql, as the superuser, connected to the context's database):
--
--   psql -v ON_ERROR_STOP=1 -U postgres -d clinic -v DBNAME=clinic \
--        -v PROVISIONER_PASSWORD="$REGISTRY_CLINIC_DB_PASSWORD" -f context-db-bootstrap.sql
--
-- Two variables, both required, neither with a default:
--   DBNAME                the name of the database psql is connected to, which the script quotes itself (:"DBNAME");
--                         another name stops the run.
--   PROVISIONER_PASSWORD  tenant_provisioner's password: the value of the Secret registry-tenant-provisioner-<alias>,
--                         taken from the secret store by the operator. No password is written in this file; the local
--                         files (compose, the demos, the tests) pass their own throw-away value. A run without it, or
--                         with an empty one, stops before it changes anything.
-- Anything that cannot substitute psql variables (JDBC, an init folder of a Postgres image) cannot run this file;
-- run it through psql. The integration tests do (IT/support/ContextDatabase).
--
-- A role belongs to the whole server, the grants to this database. In a second database of the same server the role
-- exists already: it is left as it is (its password too, so a running alias is never cut off), and only the grants on
-- this database are added. Every alias on one server therefore holds the same password in its Secret. To change the
-- password later, run ALTER ROLE tenant_provisioner PASSWORD ... once per server and update every Secret of it.
--
-- tenant_provisioner: the registry's login in this database (R11). It creates a tenant's schema and roles and
--   nothing else: LOGIN CREATEROLE, CONNECT and CREATE on the database, and the tenant_owner role to own the schemas
--   it makes. It can hand ref_reader and tenant_platform to the tenant roles it creates, never use them itself.
-- The services never hold it.
\set ON_ERROR_STOP on

\if :{?DBNAME}
    SELECT :'DBNAME' <> current_database() AS dbname_wrong \gset
\else
    \set dbname_wrong true
\endif
\if :dbname_wrong
    DO $$ BEGIN RAISE EXCEPTION 'context-db-bootstrap.sql needs -v DBNAME=<the database psql is connected to>'; END $$;
\endif
\if :{?PROVISIONER_PASSWORD}
    SELECT :'PROVISIONER_PASSWORD' = '' AS provisioner_password_missing \gset
\else
    \set provisioner_password_missing true
\endif
\if :provisioner_password_missing
    DO $$ BEGIN RAISE EXCEPTION 'context-db-bootstrap.sql needs -v PROVISIONER_PASSWORD=<the value of the Secret registry-tenant-provisioner-<alias>>'; END $$;
\endif

DO $$
BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname = 'tenant_provisioner') THEN
        RAISE NOTICE 'tenant_provisioner exists on this server: its password is left as it is, only the grants on % are added',
            current_database();
    END IF;
END
$$;
SELECT format('CREATE ROLE tenant_provisioner LOGIN CREATEROLE PASSWORD %L', :'PROVISIONER_PASSWORD')
 WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'tenant_provisioner') \gexec
ALTER ROLE tenant_provisioner LOGIN CREATEROLE;

GRANT CONNECT, CREATE ON DATABASE :"DBNAME" TO tenant_provisioner;
GRANT tenant_owner TO tenant_provisioner WITH INHERIT TRUE, SET TRUE;
GRANT ref_reader TO tenant_provisioner WITH ADMIN TRUE, INHERIT FALSE, SET FALSE;
GRANT tenant_platform TO tenant_provisioner WITH ADMIN TRUE, INHERIT FALSE, SET FALSE;

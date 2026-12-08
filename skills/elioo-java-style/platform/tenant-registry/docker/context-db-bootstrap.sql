-- Local only (compose and the demos): the registry's login in a bounded context's database, run once in each such
-- database, as the superuser, after the tenancy bootstrap.sql (plan 1) has made tenant_owner, ref_reader and
-- tenant_platform there. Production creates the same login through the platform's database provisioning, with a
-- secret from its secret store.
--
-- How to run it (psql, as the superuser, connected to the context's database; once per database, not idempotent):
--
--   psql -v ON_ERROR_STOP=1 -U postgres -d clinic -v DBNAME=clinic -f context-db-bootstrap.sql
--
-- The one variable is DBNAME: the name of the database psql is connected to, which the script quotes itself
-- (:"DBNAME"). Without it psql stops at the GRANT with a syntax error. Anything that cannot substitute psql
-- variables (JDBC, an init folder of a Postgres image) must replace :"DBNAME" with the quoted name first.
-- The integration tests run it through psql in the container (IT/support/ContextDatabase).
--
-- tenant_provisioner: the registry's login in this database (R11). It creates a tenant's schema and roles and
--   nothing else: LOGIN CREATEROLE and CREATE on the database, and the tenant_owner role to own the schemas it
--   makes. It can hand ref_reader and tenant_platform to the tenant roles it creates, never use them itself.
-- The services never hold it.
CREATE ROLE tenant_provisioner LOGIN CREATEROLE PASSWORD 'tenant_provisioner_local';

GRANT CREATE ON DATABASE :"DBNAME" TO tenant_provisioner;
GRANT tenant_owner TO tenant_provisioner WITH INHERIT TRUE, SET TRUE;
GRANT ref_reader TO tenant_provisioner WITH ADMIN TRUE, INHERIT FALSE, SET FALSE;
GRANT tenant_platform TO tenant_provisioner WITH ADMIN TRUE, INHERIT FALSE, SET FALSE;

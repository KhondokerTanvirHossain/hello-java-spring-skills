-- Local only (compose and the integration tests): the two database users, created by the Postgres
-- image on first start, as the superuser, in the database it makes. The passwords are for a throw-away
-- database on a developer's machine; production users and secrets come from the platform's secret
-- store.
--
-- audit_owner: Liquibase and the retention run mode (the migrate and retention run modes only; the
--              service itself never holds it). Owns the database, so it creates the audit schema and
--              the Liquibase tables.
-- audit_app:   the service. It is granted its few privileges by changeset grant-runtime-user.sql.
CREATE ROLE audit_owner LOGIN PASSWORD 'audit_owner_local';
CREATE ROLE audit_app LOGIN PASSWORD 'audit_app_local';

ALTER DATABASE audit OWNER TO audit_owner;
REVOKE ALL ON DATABASE audit FROM PUBLIC;
GRANT CONNECT ON DATABASE audit TO audit_app;

-- Local only (compose and the integration tests): the two database users, created by the Postgres
-- image on first start, as the superuser, in the database it makes. The passwords are for a throw-away
-- database on a developer's machine; production users and secrets come from the platform's secret
-- store.
--
-- registry_owner: Liquibase (the migrate run mode only; the service itself never holds it). Owns the
--                 database, so it creates the registry schema and the Liquibase tables.
-- registry_app:   the service. It is granted its few privileges by changeset grant-runtime-user.sql.
CREATE ROLE registry_owner LOGIN PASSWORD 'registry_owner_local';
CREATE ROLE registry_app LOGIN PASSWORD 'registry_app_local';

ALTER DATABASE registry OWNER TO registry_owner;
REVOKE ALL ON DATABASE registry FROM PUBLIC;
GRANT CONNECT ON DATABASE registry TO registry_app;

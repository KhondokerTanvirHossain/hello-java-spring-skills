-- Local runs and tests only (docker-entrypoint-initdb.d): the runtime user the application signs in
-- as. The container's own user (POSTGRES_USER) owns the database and the flags schema, and
-- Liquibase runs as it; the changesets grant this role only what it needs. The password is for
-- local use only; every other environment provisions its own users (see the README).
CREATE ROLE flags_app LOGIN PASSWORD 'flags_app';
GRANT CONNECT ON DATABASE flags TO flags_app;

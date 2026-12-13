--liquibase formatted sql

--changeset elioo:2026-12-04-create-schema
--validCheckSum: ANY
--comment: The flags server's schema. Every table names it (flags.<table>), so it must exist before the first table.
-- IF NOT EXISTS only here: a schema has no shape to drift, and whoever provisions the database
-- may create it ahead of the app (GUIDE §10). Applied once.
-- ${runtimeUser} is the application's own database user (spring.liquibase.parameters.runtimeUser);
-- Liquibase runs as the schema's owner, so the runtime user may use the schema but never change it.
-- Edited once after it was applied (F81 quoted the name), so it accepts ANY checksum (F95, GUIDE §10): the
-- checksum covers the SQL with ${runtimeUser} filled in, so the earlier one differs per deployment and no
-- single value could be listed. For a name that applied unquoted the grant is the same. Never edit it again.
CREATE SCHEMA IF NOT EXISTS flags;

COMMENT ON SCHEMA flags IS 'The flags server: ff4j flags and properties, console accounts, the audit trail and service registrations.';

GRANT USAGE ON SCHEMA flags TO "${runtimeUser}";

--rollback DROP SCHEMA flags;

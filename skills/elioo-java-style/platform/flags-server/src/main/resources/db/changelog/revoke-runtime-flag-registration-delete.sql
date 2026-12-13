--liquibase formatted sql

--changeset elioo:2026-12-13-revoke-runtime-flag-registration-delete
--comment: The runtime user never deletes a registration (RegisteredFlags inserts, updates and reads), so it loses the DELETE that grant-runtime-user.sql gave it (§5.6).
--
-- "${runtimeUser}" is quoted, as in every changeset here, so a name with a hyphen or capitals is
-- taken exactly as written. One changeset per file; never edit this file once it has been applied.
REVOKE DELETE ON flags.flag_registration FROM "${runtimeUser}";

--rollback GRANT DELETE ON flags.flag_registration TO "${runtimeUser}";

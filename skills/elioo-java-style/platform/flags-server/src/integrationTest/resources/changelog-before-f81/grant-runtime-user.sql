--liquibase formatted sql

--changeset elioo:2026-12-04-grant-runtime-user logicalFilePath:db/changelog/grant-runtime-user.sql
--comment: The runtime user's rights (§5.6): read and write on the ff4j, account and registration tables; only INSERT and SELECT on the audit trail.
-- Liquibase runs as the schema's owner, who can always change its own tables; the application runs
-- as ${runtimeUser} (spring.liquibase.parameters.runtimeUser), so these grants are all it may do.
-- Accounts are disabled, never deleted: no DELETE on console_user.
GRANT SELECT, INSERT, UPDATE, DELETE ON flags.FF4J_FEATURES, flags.FF4J_ROLES,
    flags.FF4J_CUSTOM_PROPERTIES, flags.FF4J_PROPERTIES TO ${runtimeUser};
GRANT SELECT, INSERT, UPDATE ON flags.console_user TO ${runtimeUser};
GRANT SELECT, INSERT, UPDATE, DELETE ON flags.flag_registration TO ${runtimeUser};
GRANT SELECT, INSERT ON flags.audit_event TO ${runtimeUser};

--rollback REVOKE ALL ON flags.FF4J_FEATURES, flags.FF4J_ROLES, flags.FF4J_CUSTOM_PROPERTIES, flags.FF4J_PROPERTIES, flags.console_user, flags.flag_registration, flags.audit_event FROM ${runtimeUser};

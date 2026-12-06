--liquibase formatted sql

--changeset elioo:2026-12-04-create-ff4j-roles-table
--comment: ff4j's feature permissions, copied from ff4j-core 3.0.0's schema-ddl.sql (column names and sizes as there, unquoted).
CREATE TABLE flags.FF4J_ROLES (
    FEAT_UID      VARCHAR(100) REFERENCES flags.FF4J_FEATURES(FEAT_UID),
    ROLE_NAME     VARCHAR(100),
    PRIMARY KEY(FEAT_UID, ROLE_NAME)
);

COMMENT ON TABLE  flags.FF4J_ROLES           IS 'ff4j feature permissions: one row per feature and role.';
COMMENT ON COLUMN flags.FF4J_ROLES.FEAT_UID  IS 'The feature (FK -> flags.FF4J_FEATURES.FEAT_UID).';
COMMENT ON COLUMN flags.FF4J_ROLES.ROLE_NAME IS 'A role the feature is granted to.';

--rollback DROP TABLE flags.FF4J_ROLES;

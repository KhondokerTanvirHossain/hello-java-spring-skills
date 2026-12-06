--liquibase formatted sql

--changeset elioo:2026-12-04-create-ff4j-features-table
--comment: ff4j's features, copied from ff4j-core 3.0.0's schema-ddl.sql (column names and sizes as there, unquoted).
-- The Spring-JDBC store reads and writes this table by these names; never rename a column here.
CREATE TABLE flags.FF4J_FEATURES (
    FEAT_UID      VARCHAR(100),
    ENABLE        INTEGER NOT NULL,
    DESCRIPTION   VARCHAR(1000),
    STRATEGY      VARCHAR(1000),
    EXPRESSION    VARCHAR(255),
    GROUPNAME     VARCHAR(100),
    PRIMARY KEY(FEAT_UID)
);

COMMENT ON TABLE  flags.FF4J_FEATURES             IS 'ff4j features: one row per flag (a route flag is route.<METHOD>.<pattern>).';
COMMENT ON COLUMN flags.FF4J_FEATURES.FEAT_UID    IS 'The feature''s uid.';
COMMENT ON COLUMN flags.FF4J_FEATURES.ENABLE      IS '1 on, 0 off.';
COMMENT ON COLUMN flags.FF4J_FEATURES.DESCRIPTION IS 'Free text shown in the console.';
COMMENT ON COLUMN flags.FF4J_FEATURES.STRATEGY    IS 'The flipping strategy''s class name; NULL is none.';
COMMENT ON COLUMN flags.FF4J_FEATURES.EXPRESSION  IS 'The strategy''s init parameters, as ff4j writes them.';
COMMENT ON COLUMN flags.FF4J_FEATURES.GROUPNAME   IS 'The feature''s group: the service that owns it.';

--rollback DROP TABLE flags.FF4J_FEATURES;

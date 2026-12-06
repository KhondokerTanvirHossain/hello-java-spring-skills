--liquibase formatted sql

--changeset elioo:2026-12-04-create-ff4j-custom-properties-table
--comment: ff4j's per-feature properties, copied from ff4j-core 3.0.0's schema-ddl.sql (column names and sizes as there, unquoted).
CREATE TABLE flags.FF4J_CUSTOM_PROPERTIES (
    PROPERTY_ID   VARCHAR(100) NOT NULL,
    CLAZZ         VARCHAR(255) NOT NULL,
    CURRENTVALUE  VARCHAR(255),
    FIXEDVALUES   VARCHAR(1000),
    DESCRIPTION   VARCHAR(1000),
    FEAT_UID      VARCHAR(100) REFERENCES flags.FF4J_FEATURES(FEAT_UID),
    PRIMARY KEY(PROPERTY_ID, FEAT_UID)
);

COMMENT ON TABLE  flags.FF4J_CUSTOM_PROPERTIES              IS 'ff4j custom properties: one row per feature and property.';
COMMENT ON COLUMN flags.FF4J_CUSTOM_PROPERTIES.PROPERTY_ID  IS 'The property''s name.';
COMMENT ON COLUMN flags.FF4J_CUSTOM_PROPERTIES.CLAZZ        IS 'The ff4j property class (its type).';
COMMENT ON COLUMN flags.FF4J_CUSTOM_PROPERTIES.CURRENTVALUE IS 'The value, as a string.';
COMMENT ON COLUMN flags.FF4J_CUSTOM_PROPERTIES.FIXEDVALUES  IS 'The allowed values, comma-separated; NULL is any.';
COMMENT ON COLUMN flags.FF4J_CUSTOM_PROPERTIES.DESCRIPTION  IS 'Free text shown in the console.';
COMMENT ON COLUMN flags.FF4J_CUSTOM_PROPERTIES.FEAT_UID     IS 'The feature (FK -> flags.FF4J_FEATURES.FEAT_UID).';

--rollback DROP TABLE flags.FF4J_CUSTOM_PROPERTIES;

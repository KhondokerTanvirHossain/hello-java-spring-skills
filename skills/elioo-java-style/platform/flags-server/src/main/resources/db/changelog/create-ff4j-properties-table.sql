--liquibase formatted sql

--changeset elioo:2026-12-04-create-ff4j-properties-table
--comment: ff4j's properties (the switches), copied from ff4j-core 3.0.0's schema-ddl.sql (column names and sizes as there, unquoted).
CREATE TABLE flags.FF4J_PROPERTIES (
    PROPERTY_ID   VARCHAR(100) NOT NULL,
    CLAZZ         VARCHAR(255) NOT NULL,
    CURRENTVALUE  VARCHAR(255),
    FIXEDVALUES   VARCHAR(1000),
    DESCRIPTION   VARCHAR(1000),
    PRIMARY KEY(PROPERTY_ID)
);

COMMENT ON TABLE  flags.FF4J_PROPERTIES              IS 'ff4j properties: one row per switch (<service>.<name>).';
COMMENT ON COLUMN flags.FF4J_PROPERTIES.PROPERTY_ID  IS 'The property''s name.';
COMMENT ON COLUMN flags.FF4J_PROPERTIES.CLAZZ        IS 'The ff4j property class (its type).';
COMMENT ON COLUMN flags.FF4J_PROPERTIES.CURRENTVALUE IS 'The value, as a string.';
COMMENT ON COLUMN flags.FF4J_PROPERTIES.FIXEDVALUES  IS 'The allowed values (a switch''s variants), comma-separated; NULL is any.';
COMMENT ON COLUMN flags.FF4J_PROPERTIES.DESCRIPTION  IS 'Free text shown in the console.';

--rollback DROP TABLE flags.FF4J_PROPERTIES;

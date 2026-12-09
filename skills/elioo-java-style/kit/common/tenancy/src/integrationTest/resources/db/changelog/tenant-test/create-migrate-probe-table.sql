--liquibase formatted sql

--changeset elioo-test:create-migrate-probe-table
--comment: A table the kit's migrate tests create in every tenant schema (P51); it names no schema, as a tenant table never does.
CREATE TABLE migrate_probe (
    id     uuid PRIMARY KEY,
    label  text
);

--rollback DROP TABLE migrate_probe;

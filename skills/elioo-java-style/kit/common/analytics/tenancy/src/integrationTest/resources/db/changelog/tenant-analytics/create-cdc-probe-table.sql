--liquibase formatted sql

--changeset elioo-test:create-cdc-probe-table
--comment: A table the kit's analytics tests publish from every tenant schema (P52); it names no schema, as a tenant table never does.
CREATE TABLE cdc_probe (
    id     uuid PRIMARY KEY,
    label  text
);

--rollback DROP TABLE cdc_probe;

--liquibase formatted sql

--changeset elioo-test:add-cdc-probe-columns
--comment: The next release's tenant changeset: one column the allowlist adds in the same release (note), one it does not (hidden).
ALTER TABLE cdc_probe ADD COLUMN note text;
ALTER TABLE cdc_probe ADD COLUMN hidden text;

--rollback ALTER TABLE cdc_probe DROP COLUMN hidden;
--rollback ALTER TABLE cdc_probe DROP COLUMN note;

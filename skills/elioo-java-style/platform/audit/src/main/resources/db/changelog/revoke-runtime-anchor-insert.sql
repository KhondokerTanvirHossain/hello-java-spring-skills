--liquibase formatted sql

--changeset elioo:2026-12-06-revoke-runtime-anchor-insert
--comment: Only the owner writes chain anchors (GUIDE §17): the runtime user keeps SELECT on chain_anchor, loses INSERT.
-- An anchor tells the verifier that rows before it were dropped by retention. The retention run mode writes
-- them, as the owner; the service never does. Left to the runtime user, its credentials could forge an anchor
-- over rows it cannot delete, and the owner's deletion of young rows would look like retention.
REVOKE INSERT ON audit.chain_anchor FROM "${runtimeUser}";

--rollback GRANT INSERT ON audit.chain_anchor TO "${runtimeUser}";

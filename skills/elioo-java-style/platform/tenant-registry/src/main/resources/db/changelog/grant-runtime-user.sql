--liquibase formatted sql

--changeset elioo:2026-12-08-grant-runtime-user
--comment: What the service's own database user may do (GUIDE §18): read and write the registry's working tables, only add to the history, never change the schema.
-- ${runtimeUser} is the Liquibase parameter spring.liquibase.parameters.runtimeUser (REGISTRY_DB_USER). No DELETE
-- anywhere but tenant_host (a tenant's hosts are replaced with its change) and the outbox (the relay deletes the
-- rows it has sent, after the retention), and no UPDATE or DELETE on tenant_history: nobody in the application can
-- edit the registry's trail, or remove a tenant's record.
GRANT USAGE ON SCHEMA registry TO "${runtimeUser}";
GRANT SELECT, INSERT, UPDATE ON registry.tenant, registry.tenant_step, registry.migration_report,
    registry.command_result TO "${runtimeUser}";
GRANT SELECT, INSERT, UPDATE, DELETE ON registry.outbox_event TO "${runtimeUser}";
GRANT USAGE ON SEQUENCE registry.outbox_event_seq_seq TO "${runtimeUser}";
GRANT SELECT, INSERT, DELETE ON registry.tenant_host TO "${runtimeUser}";
GRANT INSERT, SELECT ON registry.tenant_history TO "${runtimeUser}";

--rollback REVOKE ALL ON registry.tenant, registry.tenant_step, registry.migration_report, registry.command_result, registry.outbox_event, registry.tenant_host, registry.tenant_history FROM "${runtimeUser}";
--rollback REVOKE USAGE ON SEQUENCE registry.outbox_event_seq_seq FROM "${runtimeUser}";
--rollback REVOKE USAGE ON SCHEMA registry FROM "${runtimeUser}";

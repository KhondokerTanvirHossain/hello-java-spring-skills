--liquibase formatted sql

--changeset elioo:2026-12-06-grant-runtime-user
--comment: What the service's own database user may do (GUIDE §17): insert and read audit rows, move a stream head forward, nothing else.
-- ${runtimeUser} is the Liquibase parameter spring.liquibase.parameters.runtimeUser (AUDIT_DB_USER). No
-- DELETE or TRUNCATE anywhere and no UPDATE but on stream_head: nobody in the application can edit an audit
-- row. Only the owner makes partitions, drops them and prunes (the retention run mode). A partition made
-- later needs no grant: the privileges of a partitioned table are those of its parent.
GRANT USAGE ON SCHEMA audit TO "${runtimeUser}";
GRANT INSERT, SELECT ON audit.audit_event, audit.activity_record, audit.audit_quarantine, audit.audit_dedupe,
    audit.chain_anchor TO "${runtimeUser}";
GRANT SELECT, INSERT, UPDATE ON audit.stream_head TO "${runtimeUser}";

--rollback REVOKE ALL ON audit.audit_event, audit.activity_record, audit.audit_quarantine, audit.audit_dedupe, audit.chain_anchor, audit.stream_head FROM "${runtimeUser}";
--rollback REVOKE USAGE ON SCHEMA audit FROM "${runtimeUser}";

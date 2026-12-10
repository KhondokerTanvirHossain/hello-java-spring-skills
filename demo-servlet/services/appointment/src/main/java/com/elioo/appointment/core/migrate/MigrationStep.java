package com.elioo.appointment.core.migrate;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * Work a service does on the database after its changelogs, as the migrator (R19). Every
 * {@code MigrationStep} bean runs in {@code @Order} order on the migrator's own connection, with no
 * {@code SET ROLE}. A step that throws fails its database or schema: the run reports it by the
 * exception's class and exits with 1. A step must be safe to run again: every deploy runs it.
 *
 * <p>Concurrency: {@link #afterDatabase} runs once per database alias, before any tenant schema of that alias is
 * migrated. {@link #afterTenantSchema} runs <em>concurrently</em>, for up to {@code elioo.migrate.parallelism} tenant
 * schemas at once, each call on its own migrator connection. A step that touches an object shared between schemas
 * (one publication, one sequence, one table of the platform schema) must serialise itself, for example with an
 * advisory lock or by taking the object's lock inside its own transaction.
 */
public interface MigrationStep {

    /** The alias of the one database a service without tenancy has. */
    String MAIN = "main";

    /** After a database's changelogs: {@link #MAIN} without tenancy; each database alias with it. */
    void afterDatabase(Connection migrator, String databaseAlias) throws SQLException;

    /**
     * After one tenant schema's changelog, in deploy and watch, before that schema's result is reported. Called
     * concurrently for different schemas (see the class comment).
     */
    default void afterTenantSchema(Connection migrator, String tenantId, String schema) throws SQLException {
    }
}

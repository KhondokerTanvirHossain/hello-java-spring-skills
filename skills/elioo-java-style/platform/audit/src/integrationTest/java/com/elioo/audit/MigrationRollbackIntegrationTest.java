package com.elioo.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;

/**
 * Every changeset rolls back (GUIDE §10, P13), in a database of its own beside the service's, as the
 * owner: after a full rollback the schema is gone, and the changelog applies again.
 */
@DisplayName("The audit changelog")
class MigrationRollbackIntegrationTest {

    private static final String DATABASE = "audit_rollback";

    private static String jdbcUrl() {
        return AuditDatabase.POSTGRES.getJdbcUrl().replace("/audit?", "/" + DATABASE + "?")
                .replaceAll("/audit$", "/" + DATABASE);
    }

    private static Liquibase liquibase(Connection connection) throws Exception {
        Database database = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(connection));
        Liquibase liquibase = new Liquibase("db/changelog/db.changelog-master.yaml", new ClassLoaderResourceAccessor(), database);
        liquibase.setChangeLogParameter("runtimeUser", AuditDatabase.RUNTIME);
        liquibase.setChangeLogParameter("tenancyEnabled", "true");
        return liquibase;
    }

    private static long scalar(Connection connection, String sql) throws Exception {
        try (Statement statement = connection.createStatement(); var rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    @Test
    @DisplayName("after a full rollback the schema is gone, and the changelog applies again")
    void everyChangesetRollsBack() throws Exception {
        try (Connection superuser = AuditDatabase.asSuperuser(); Statement statement = superuser.createStatement()) {
            statement.executeUpdate("CREATE DATABASE " + DATABASE + " OWNER " + AuditDatabase.OWNER);
        }
        try (Connection connection = DriverManager.getConnection(jdbcUrl(), AuditDatabase.OWNER, AuditDatabase.OWNER_PASSWORD);
             Liquibase liquibase = liquibase(connection)) {
            liquibase.update(new Contexts(), new LabelExpression());
            long applied = scalar(connection, "SELECT count(*) FROM databasechangelog");
            assertThat(applied).isPositive();

            liquibase.rollback((int) applied, new Contexts(), new LabelExpression());

            assertThat(scalar(connection, "SELECT count(*) FROM information_schema.schemata WHERE schema_name = 'audit'"))
                    .as("schema audit after a full rollback").isZero();
            assertThat(scalar(connection, "SELECT count(*) FROM databasechangelog")).isZero();

            liquibase.update(new Contexts(), new LabelExpression());
            assertThat(scalar(connection, "SELECT count(*) FROM databasechangelog")).isEqualTo(applied);
        }
    }
}

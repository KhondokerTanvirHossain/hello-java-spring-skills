package com.elioo.appointment.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;

/**
 * The real changelog against an empty Postgres (GUIDE §10): it applies cleanly, creates the
 * schema, and a second run changes nothing.
 */
@Testcontainers
@DisplayName("Liquibase changelog")
class LiquibaseMigrationTest {

    private static final String MASTER_CHANGELOG = "db/changelog/db.changelog-master.yaml";
    private static final String SCHEMA = "appointment";

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

    /** Runs the changelog on its own connection: closing Liquibase closes it. */
    private void migrate() throws Exception {
        try (Connection connection = connect();
             Liquibase liquibase = liquibase(connection)) {
            liquibase.update(new Contexts(), new LabelExpression());
        }
    }

    /** Rolls back the given number of changesets, newest first, with each one's --rollback. */
    private void rollBack(int changeSets) throws Exception {
        try (Connection connection = connect();
             Liquibase liquibase = liquibase(connection)) {
            liquibase.rollback(changeSets, new Contexts(), new LabelExpression());
        }
    }

    private static Liquibase liquibase(Connection connection) throws Exception {
        Database database = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(connection));
        return new Liquibase(MASTER_CHANGELOG, new ClassLoaderResourceAccessor(), database);
    }

    private Connection connect() throws Exception {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private List<String> tablesInSchema(Connection connection) throws Exception {
        List<String> names = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT table_name FROM information_schema.tables WHERE table_schema = '" + SCHEMA + "'")) {
            while (rs.next()) {
                names.add(rs.getString(1));
            }
        }
        return names;
    }

    private boolean schemaExists(Connection connection) throws Exception {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT count(*) FROM information_schema.schemata WHERE schema_name = '" + SCHEMA + "'")) {
            rs.next();
            return rs.getLong(1) == 1;
        }
    }

    private String schemaComment(Connection connection) throws Exception {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT obj_description(oid, 'pg_namespace') FROM pg_namespace WHERE nspname = '" + SCHEMA + "'")) {
            rs.next();
            return rs.getString(1);
        }
    }

    private long appliedChangeSets(Connection connection) throws Exception {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT count(*) FROM databasechangelog")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    @Test
    @DisplayName("applies cleanly to an empty database and creates the schema and its tables")
    void appliesToAnEmptyDatabase() throws Exception {
        migrate();

        try (Connection connection = connect()) {
            assertThat(schemaExists(connection)).as("schema " + SCHEMA + " exists").isTrue();
            assertThat(tablesInSchema(connection)).contains("idempotency_key", "patient", "doctor", "appointment");
            assertThat(schemaComment(connection)).as("comment on schema " + SCHEMA)
                    .isEqualTo("Patients, doctors and the appointments patients ask doctors for.");
        }
    }

    @Test
    @DisplayName("re-running the changelog is a no-op (checksums stable, nothing re-applied)")
    void secondRunIsANoOp() throws Exception {
        migrate();
        long before;
        try (Connection connection = connect()) {
            before = appliedChangeSets(connection);
        }

        migrate();

        try (Connection connection = connect()) {
            assertThat(before).as("changesets applied by the first run").isPositive();
            assertThat(appliedChangeSets(connection)).isEqualTo(before);
        }
    }

    @Test
    @DisplayName("every changeset rolls back (P13): after a full rollback the schema is gone, and the changelog applies again")
    void everyChangesetRollsBack() throws Exception {
        migrate();
        long applied;
        try (Connection connection = connect()) {
            applied = appliedChangeSets(connection);
        }

        rollBack((int) applied);

        try (Connection connection = connect()) {
            assertThat(schemaExists(connection)).as("schema " + SCHEMA + " after a full rollback").isFalse();
            assertThat(appliedChangeSets(connection)).isZero();
        }

        migrate();

        try (Connection connection = connect()) {
            assertThat(appliedChangeSets(connection)).isEqualTo(applied);
        }
    }
}

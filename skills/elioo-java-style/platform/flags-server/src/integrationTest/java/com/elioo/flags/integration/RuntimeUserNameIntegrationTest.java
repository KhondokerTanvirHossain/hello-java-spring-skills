package com.elioo.flags.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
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
 * The changelog with a runtime user whose name has a hyphen (§5.6), in a database of its own beside
 * the server's, as the owner. Every changeset quotes the name, so it is taken exactly as written:
 * unquoted, the first grant is a syntax error.
 */
@DisplayName("The changelog with a hyphenated runtime user")
class RuntimeUserNameIntegrationTest {

    private static final String DATABASE = "flags_runtime_name";
    private static final String OWNER = "flags_owner";
    private static final String RUNTIME = "flags-app";

    private static String jdbcUrl() {
        return AbstractFlagsServerTest.POSTGRES.getJdbcUrl().replace("/flags?", "/" + DATABASE + "?")
                .replaceAll("/flags$", "/" + DATABASE);
    }

    private static Liquibase liquibase(Connection connection) throws Exception {
        Database database = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(connection));
        Liquibase liquibase = new Liquibase("db/changelog/db.changelog-master.yaml", new ClassLoaderResourceAccessor(), database);
        liquibase.setChangeLogParameter("runtimeUser", RUNTIME);
        return liquibase;
    }

    private static boolean may(Connection connection, String table, String privilege) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("SELECT has_table_privilege(?, ?, ?)")) {
            statement.setString(1, RUNTIME);
            statement.setString(2, table);
            statement.setString(3, privilege);
            try (ResultSet rs = statement.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    private static long scalar(Connection connection, String sql) throws Exception {
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    @Test
    @DisplayName("applies, grants the runtime user exactly its rights (no DELETE on registrations), and rolls back")
    void hyphenatedRuntimeUserIsGrantedAsWritten() throws Exception {
        try (Connection owner = DriverManager.getConnection(AbstractFlagsServerTest.POSTGRES.getJdbcUrl(), OWNER, OWNER);
             Statement statement = owner.createStatement()) {
            statement.executeUpdate("CREATE ROLE \"" + RUNTIME + "\" LOGIN PASSWORD 'flags-app'");
            statement.executeUpdate("CREATE DATABASE " + DATABASE + " OWNER " + OWNER);
        }
        try (Connection connection = DriverManager.getConnection(jdbcUrl(), OWNER, OWNER);
             Liquibase liquibase = liquibase(connection)) {
            liquibase.update(new Contexts(), new LabelExpression());

            assertThat(scalar(connection, "SELECT count(*) FROM information_schema.schemata WHERE schema_name = 'flags'"))
                    .isEqualTo(1);
            assertThat(may(connection, "flags.console_user", "UPDATE")).isTrue();
            assertThat(may(connection, "flags.ff4j_features", "DELETE")).isTrue();
            assertThat(may(connection, "flags.flag_registration", "INSERT")).isTrue();
            assertThat(may(connection, "flags.flag_registration", "UPDATE")).isTrue();
            assertThat(may(connection, "flags.flag_registration", "DELETE")).as("a registration is never deleted").isFalse();
            assertThat(may(connection, "flags.console_user", "DELETE")).isFalse();
            assertThat(may(connection, "flags.audit_event", "INSERT")).isTrue();
            assertThat(may(connection, "flags.audit_event", "UPDATE")).isFalse();

            long applied = scalar(connection, "SELECT count(*) FROM databasechangelog");
            liquibase.rollback((int) applied, new Contexts(), new LabelExpression());

            assertThat(scalar(connection, "SELECT count(*) FROM information_schema.schemata WHERE schema_name = 'flags'"))
                    .as("schema flags after a full rollback").isZero();
        }
    }
}

package com.elioo.tenants.database;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.Container.ExecResult;

import com.elioo.tenants.support.ContextDatabase;

/**
 * {@code docker/context-db-bootstrap.sql} run through psql as a DBA runs it: the password comes from the operator, and
 * the script runs again in a second context database of the same server.
 */
@DisplayName("context-db-bootstrap.sql")
class ContextDbBootstrapIntegrationTest {

    private static ContextDatabase server;

    @BeforeAll
    static void start() {
        server = new ContextDatabase().start();
    }

    @AfterAll
    static void stop() {
        server.close();
    }

    @Test
    @DisplayName("a run without PROVISIONER_PASSWORD stops before it grants anything")
    void refusesARunWithoutAPassword() throws SQLException {
        server.createDatabase("ctx_no_password");

        ExecResult result = server.runProvisionerBootstrap("ctx_no_password");

        assertThat(result.getExitCode()).isNotZero();
        assertThat(result.getStderr()).contains("PROVISIONER_PASSWORD");
        assertThat(provisionerMay("ctx_no_password", "CREATE")).isFalse();
    }

    @Test
    @DisplayName("a run with an empty PROVISIONER_PASSWORD stops too")
    void refusesAnEmptyPassword() throws SQLException {
        server.createDatabase("ctx_empty_password");

        ExecResult result = server.runProvisionerBootstrap("ctx_empty_password", "PROVISIONER_PASSWORD=");

        assertThat(result.getExitCode()).isNotZero();
        assertThat(result.getStderr()).contains("PROVISIONER_PASSWORD");
        assertThat(provisionerMay("ctx_empty_password", "CREATE")).isFalse();
    }

    @Test
    @DisplayName("the grants land on the connected database, whatever -v DBNAME says: psql sets DBNAME itself")
    void grantsOnTheConnectedDatabase() throws SQLException {
        server.createDatabase("ctx_dbname");

        ExecResult result = server.runProvisionerBootstrap("ctx_dbname", "DBNAME=postgres",
                "PROVISIONER_PASSWORD=" + ContextDatabase.PROVISIONER_PASSWORD);

        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
        assertThat(provisionerMay("ctx_dbname", "CREATE")).isTrue();
        assertThat(provisionerMay("postgres", "CREATE")).isFalse();
    }

    @Test
    @DisplayName("in a second database of the same server it adds the grants and leaves the password as it is")
    void runsInASecondDatabaseOfTheSameServer() throws SQLException {
        server.createDatabase("ctx_second");

        ExecResult result = server.runProvisionerBootstrap("ctx_second", "PROVISIONER_PASSWORD=another-value");

        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
        assertThat(provisionerMay("ctx_second", "CONNECT")).isTrue();
        assertThat(provisionerMay("ctx_second", "CREATE")).isTrue();
        try (Connection connection = server.connect("ctx_second", ContextDatabase.PROVISIONER, ContextDatabase.PROVISIONER_PASSWORD);
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA t_bootstrap_probe AUTHORIZATION tenant_owner");
        }
        assertThatThrownBy(() -> server.connect("ctx_second", ContextDatabase.PROVISIONER, "another-value").close())
                .isInstanceOf(SQLException.class);
    }

    @Test
    @DisplayName("a second run in the same database is no error")
    void isIdempotent() {
        ExecResult result = server.runProvisionerBootstrap(ContextDatabase.DATABASE,
                "PROVISIONER_PASSWORD=" + ContextDatabase.PROVISIONER_PASSWORD);

        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
    }

    @Test
    @DisplayName("the login connects to a database whose CONNECT is revoked from PUBLIC")
    void grantsConnect() throws SQLException {
        server.createDatabase("ctx_private");
        server.asSuperuser("REVOKE CONNECT ON DATABASE ctx_private FROM PUBLIC");

        ExecResult result = server.runProvisionerBootstrap("ctx_private",
                "PROVISIONER_PASSWORD=" + ContextDatabase.PROVISIONER_PASSWORD);

        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
        try (Connection connection = server.connect("ctx_private", ContextDatabase.PROVISIONER, ContextDatabase.PROVISIONER_PASSWORD)) {
            assertThat(connection.isValid(5)).isTrue();
        }
    }

    private static boolean provisionerMay(String database, String privilege) throws SQLException {
        try (Connection connection = server.superuser();
                var statement = connection.prepareStatement("SELECT has_database_privilege(?, ?, ?)")) {
            statement.setString(1, ContextDatabase.PROVISIONER);
            statement.setString(2, database);
            statement.setString(3, privilege);
            try (ResultSet rs = statement.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }
}

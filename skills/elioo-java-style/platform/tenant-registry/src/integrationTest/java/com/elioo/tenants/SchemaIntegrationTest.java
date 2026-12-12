package com.elioo.tenants;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.tenants.support.RegistryDatabase;

/** The registry's schema as the migrate run mode leaves it, and what the runtime user may do in it. */
@DisplayName("The registry schema")
class SchemaIntegrationTest {

    private static final String INSUFFICIENT_PRIVILEGE = "42501";
    private static final String CHECK_VIOLATION = "23514";

    private static final String TENANT_COLUMNS = "(id, name, modes, status, plan, requests_per_second, created_at, updated_at, version)";

    private static String insertTenant(String id, String status) {
        return "INSERT INTO registry.tenant " + TENANT_COLUMNS + " VALUES ('" + id + "', 'Name', ARRAY['realm'], '"
                + status + "', 'free', 50, now(), now(), 0)";
    }

    private static List<String> tables(Connection connection) throws SQLException {
        List<String> names = new ArrayList<>();
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SELECT table_schema || '.' || table_name FROM information_schema.tables"
                        + " WHERE table_schema NOT IN ('pg_catalog', 'information_schema') AND table_type = 'BASE TABLE'"
                        + " ORDER BY 1")) {
            while (rs.next()) {
                names.add(rs.getString(1));
            }
        }
        return names;
    }

    private static void assertSqlState(Connection connection, String sql, String state) {
        assertThatThrownBy(() -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute(sql);
            }
        }).as(sql).isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).as(sql).isEqualTo(state));
    }

    @Test
    @DisplayName("the migration made exactly the registry's eight tables, and Liquibase's two")
    void migrateCreatesTheRegistryTables() throws Exception {
        try (Connection connection = RegistryDatabase.asOwner()) {
            assertThat(tables(connection)).containsExactlyInAnyOrder("registry.tenant", "registry.tenant_host",
                    "registry.tenant_step", "registry.migration_report", "registry.command_result", "registry.tenant_command",
                    "registry.tenant_history", "registry.outbox_event", "public.databasechangelog",
                    "public.databasechangeloglock");
        }
    }

    @Test
    @DisplayName("the runtime user can insert and read history, and cannot update, delete or truncate it")
    void runtimeUserCannotUpdateOrDeleteHistory() throws Exception {
        try (Connection connection = RegistryDatabase.asRuntime(); Statement statement = connection.createStatement()) {
            statement.executeUpdate(insertTenant("history-probe", "provisioning"));
            statement.executeUpdate("INSERT INTO registry.tenant_history (id, tenant_id, at, actor, action, detail) VALUES ('"
                    + UUID.randomUUID() + "', 'history-probe', now(), 'ann', 'created', '{}')");
            try (ResultSet rs = statement.executeQuery("SELECT count(*) FROM registry.tenant_history WHERE tenant_id = 'history-probe'")) {
                rs.next();
                assertThat(rs.getInt(1)).isEqualTo(1);
            }
            assertSqlState(connection, "UPDATE registry.tenant_history SET actor = 'bob'", INSUFFICIENT_PRIVILEGE);
            assertSqlState(connection, "DELETE FROM registry.tenant_history", INSUFFICIENT_PRIVILEGE);
            assertSqlState(connection, "TRUNCATE registry.tenant_history", INSUFFICIENT_PRIVILEGE);
            // Nothing the runtime user does removes a tenant record either: a removed tenant stays as proof.
            assertSqlState(connection, "DELETE FROM registry.tenant", INSUFFICIENT_PRIVILEGE);
        }
    }

    @Test
    @DisplayName("the runtime user can write the tenant's hosts and steps, and cannot change the schema")
    void runtimeUserCannotChangeTheSchema() throws Exception {
        try (Connection connection = RegistryDatabase.asRuntime(); Statement statement = connection.createStatement()) {
            statement.executeUpdate(insertTenant("schema-probe", "provisioning"));
            statement.executeUpdate("INSERT INTO registry.tenant_host (host, tenant_id, position) VALUES ('schema-probe.example.test', 'schema-probe', 0)");
            statement.executeUpdate("DELETE FROM registry.tenant_host WHERE tenant_id = 'schema-probe'");
            statement.executeUpdate("INSERT INTO registry.tenant_step (tenant_id, process, step, position, state, attempt)"
                    + " VALUES ('schema-probe', 'provision', 'identity', 0, 'pending', 0)");
            assertSqlState(connection, "CREATE TABLE registry.rogue (id int)", INSUFFICIENT_PRIVILEGE);
            assertSqlState(connection, "ALTER TABLE registry.tenant ADD COLUMN rogue int", "42501");
            assertSqlState(connection, "DROP TABLE registry.tenant_step", "42501");
            assertSqlState(connection, "CREATE TABLE public.rogue (id int)", INSUFFICIENT_PRIVILEGE);
        }
    }

    @Test
    @DisplayName("a status outside the five is refused by a CHECK")
    void statusCheckRefusesAnUnknownStatus() throws Exception {
        try (Connection connection = RegistryDatabase.asRuntime()) {
            assertSqlState(connection, insertTenant("status-probe", "paused"), CHECK_VIOLATION);
            for (String status : List.of("provisioning", "active", "suspended", "offboarding", "removed")) {
                try (Statement statement = connection.createStatement()) {
                    statement.executeUpdate(insertTenant("status-" + status, status));
                }
            }
        }
    }

    @Test
    @DisplayName("an id that is not a slug is refused by a CHECK")
    void slugCheckRefusesABadId() throws Exception {
        try (Connection connection = RegistryDatabase.asRuntime()) {
            for (String bad : List.of("A", "Alpha", "1alpha", "a", "-alpha", "alpha_beta", "alpha beta", "a".repeat(32))) {
                assertSqlState(connection, insertTenant(bad, "active"), CHECK_VIOLATION);
            }
            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate(insertTenant("a-1", "active"));
                statement.executeUpdate(insertTenant("a".repeat(31), "active"));
            }
        }
    }
}

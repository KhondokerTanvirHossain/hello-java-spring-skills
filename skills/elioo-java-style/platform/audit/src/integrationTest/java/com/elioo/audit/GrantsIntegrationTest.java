package com.elioo.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;

/**
 * What the service's own database user may and may not do (GUIDE §17): nothing edits an audit row. The one way it
 * removes rows, a tenant's whole, through {@code audit.remove_tenant_streams}, is open to it only where tenancy is on.
 */
@DisplayName("The runtime user's grants")
class GrantsIntegrationTest {

    private static final String INSUFFICIENT_PRIVILEGE = "42501";
    private static final Instant NOW = YearMonth.now(ZoneOffset.UTC).atDay(10).atTime(9, 0).toInstant(ZoneOffset.UTC);

    private static void assertDenied(Connection connection, String sql) {
        assertThatThrownBy(() -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute(sql);
            }
        }).as(sql).isInstanceOfSatisfying(SQLException.class,
                e -> assertThat(e.getSQLState()).as(sql).isEqualTo(INSUFFICIENT_PRIVILEGE));
    }

    @Test
    @DisplayName("it cannot update or delete an audit row, truncate anything, or delete a stream head")
    void runtimeUserCannotUpdateOrDelete() throws Exception {
        try (Connection connection = AuditDatabase.asRuntime()) {
            Map<String, String> timeColumn = Map.of("audit_event", "received_at", "audit_dedupe", "received_at",
                    "chain_anchor", "anchored_at", "audit_quarantine", "quarantined_at",
                    "activity_record", "received_at");
            for (String table : timeColumn.keySet()) {
                assertDenied(connection, "UPDATE audit." + table + " SET " + timeColumn.get(table) + " = now() WHERE false");
                assertDenied(connection, "DELETE FROM audit." + table + " WHERE false");
                assertDenied(connection, "TRUNCATE audit." + table);
            }
            assertDenied(connection, "DELETE FROM audit.stream_head WHERE false");
            assertDenied(connection, "TRUNCATE audit.stream_head");
        }
    }

    @Test
    @DisplayName("it can insert and read every table it writes")
    void runtimeUserCanInsertAndSelect() throws Exception {
        try (Connection connection = AuditDatabase.asRuntime()) {
            AuditRows.insertEvent(connection, "grants:0", 1, NOW);
            AuditRows.insertActivity(connection, NOW);
            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate("INSERT INTO audit.audit_dedupe (audit_id, received_at) VALUES ('"
                        + UUID.randomUUID() + "', now())");
                statement.executeUpdate("INSERT INTO audit.audit_quarantine (id, topic, partition, record_offset,"
                        + " error_class, quarantined_at) VALUES ('" + UUID.randomUUID()
                        + "', 'appointment.audit.v1', 0, 7, 'java.lang.IllegalStateException', now())");
                statement.executeUpdate("INSERT INTO audit.stream_head (stream, last_seq, last_hash)"
                        + " VALUES ('grants:0', 1, '" + "a".repeat(64) + "')");
            }
            for (String table : List.of("audit_event", "activity_record", "audit_dedupe", "audit_quarantine",
                    "stream_head")) {
                assertThat(AuditRows.count(connection, "SELECT count(*) FROM audit." + table))
                        .as(table).isPositive();
            }
        }
        // The owner clears what the test wrote: the runtime user cannot, which is the point.
        try (Connection owner = AuditDatabase.asOwner(); Statement statement = owner.createStatement()) {
            statement.executeUpdate("TRUNCATE audit.audit_event, audit.activity_record, audit.audit_dedupe,"
                    + " audit.chain_anchor, audit.audit_quarantine, audit.stream_head");
        }
    }

    @Test
    @DisplayName("it reads anchors but cannot write one: only the owner's retention run anchors a dropped partition")
    void runtimeUserCannotWriteAnAnchor() throws Exception {
        try (Connection connection = AuditDatabase.asRuntime()) {
            assertDenied(connection, "INSERT INTO audit.chain_anchor (stream, seq, hash, anchored_at)"
                    + " VALUES ('grants:2', 1, '" + "b".repeat(64) + "', now())");
            assertThat(AuditRows.count(connection, "SELECT count(*) FROM audit.chain_anchor")).isNotNegative();
        }
    }

    @Test
    @DisplayName("it can move a stream head forward, with the hash it expects")
    void runtimeUserCanUpdateStreamHead() throws Exception {
        try (Connection connection = AuditDatabase.asRuntime(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("INSERT INTO audit.stream_head (stream, last_seq, last_hash)"
                    + " VALUES ('grants:1', 1, '" + "a".repeat(64) + "')");
            int updated = statement.executeUpdate("UPDATE audit.stream_head SET last_seq = 2, last_hash = '"
                    + "c".repeat(64) + "' WHERE stream = 'grants:1' AND last_hash = '" + "a".repeat(64) + "'");
            assertThat(updated).isOne();
        }
        try (Connection owner = AuditDatabase.asOwner(); Statement statement = owner.createStatement()) {
            statement.executeUpdate("DELETE FROM audit.stream_head WHERE stream = 'grants:1'");
        }
    }

    @Test
    @DisplayName("it may call the tenant removal only after a migrate with AUDIT_TENANCY_ENABLED=true: each migrate"
            + " grants or revokes it again, and anything but true revokes")
    void tenantRemovalFollowsTheTenancySwitch() throws Exception {
        String database = "audit_tenancy_grant";
        try (Connection superuser = AuditDatabase.asSuperuser(); Statement statement = superuser.createStatement()) {
            statement.executeUpdate("CREATE DATABASE " + database + " OWNER " + AuditDatabase.OWNER);
        }
        String url = AuditDatabase.POSTGRES.getJdbcUrl().replace("/audit?", "/" + database + "?")
                .replaceAll("/audit$", "/" + database);

        migrate(url);
        assertThat(mayRemove(url)).as("no switch set").isFalse();
        try (Connection runtime = DriverManager.getConnection(url, AuditDatabase.RUNTIME, AuditDatabase.RUNTIME_PASSWORD)) {
            assertDenied(runtime, "SELECT * FROM audit.remove_tenant_streams('acme', gen_random_uuid())");
        }
        migrate(url, "--AUDIT_TENANCY_ENABLED=true");
        assertThat(mayRemove(url)).as("tenancy on").isTrue();
        migrate(url, "--AUDIT_TENANCY_ENABLED=false");
        assertThat(mayRemove(url)).as("tenancy off again").isFalse();
        migrate(url, "--AUDIT_TENANCY_ENABLED=yes");
        assertThat(mayRemove(url)).as("not true").isFalse();
    }

    /** The migrate run mode, through the real entry point, against {@code url}. */
    private static void migrate(String url, String... extra) {
        List<String> args = new ArrayList<>(List.of("--elioo.audit.migrate", "--AUDIT_DB_URL=" + url,
                "--AUDIT_DB_USER=" + AuditDatabase.RUNTIME,
                "--AUDIT_DB_MIGRATION_USER=" + AuditDatabase.OWNER,
                "--AUDIT_DB_MIGRATION_PASSWORD=" + AuditDatabase.OWNER_PASSWORD));
        args.addAll(List.of(extra));
        assertThat(SpringApplication.exit(AuditApplication.start(args.toArray(String[]::new)))).isZero();
    }

    private static boolean mayRemove(String url) throws SQLException {
        try (Connection owner = DriverManager.getConnection(url, AuditDatabase.OWNER, AuditDatabase.OWNER_PASSWORD);
             Statement statement = owner.createStatement();
             ResultSet rs = statement.executeQuery("SELECT has_function_privilege('" + AuditDatabase.RUNTIME
                     + "', 'audit.remove_tenant_streams(text, uuid)', 'EXECUTE')")) {
            rs.next();
            return rs.getBoolean(1);
        }
    }

    @Test
    @DisplayName("it cannot make partitions, or create anything in the schema")
    void runtimeUserCannotCreatePartitions() throws Exception {
        try (Connection connection = AuditDatabase.asRuntime()) {
            assertDenied(connection, "SELECT audit.ensure_month_partitions('audit.audit_event', date '2031-01-01', 1)");
            assertDenied(connection, "CREATE TABLE audit.rogue (id int)");
            assertDenied(connection, "CREATE TABLE audit.audit_event_y2031m01 PARTITION OF audit.audit_event"
                    + " FOR VALUES FROM ('2031-01-01') TO ('2031-02-01')");
        }
    }
}

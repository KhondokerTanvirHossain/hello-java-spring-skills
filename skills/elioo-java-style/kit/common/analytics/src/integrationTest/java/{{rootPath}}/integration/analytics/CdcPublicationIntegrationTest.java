package {{root}}.integration.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import {{root}}.core.analytics.Allowlist;
import {{root}}.core.analytics.CdcPublication;
import {{root}}.core.analytics.CdcSettings;

/**
 * The migrator's analytics publication (P52, R4) against a real Postgres with {@code wal_level=logical}.
 * The superuser stands in for the migrator; no Spring context.
 */
@Testcontainers
@DisplayName("CdcPublication")
class CdcPublicationIntegrationTest {

    private static final String PASSWORD = "cdc-secret";
    private static final String PUBLICATION = "analytics_clinic";

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine")
            .withCommand("postgres", "-c", "wal_level=logical");

    @BeforeEach
    void cleanDatabase() throws SQLException {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute("DROP PUBLICATION IF EXISTS " + PUBLICATION);
            for (String schema : List.of("clinic", "platform", "t_acme", "t_north_east", "t_new")) {
                s.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
            if (exists(c, "SELECT 1 FROM pg_roles WHERE rolname = 'cdc_clinic'")) {
                s.execute("DROP OWNED BY cdc_clinic");
                s.execute("DROP ROLE cdc_clinic");
            }
            s.execute("CREATE SCHEMA platform");
            s.execute("CREATE TABLE platform.cdc_heartbeat (id character varying(32) NOT NULL PRIMARY KEY,"
                    + " beat_at timestamptz NOT NULL, tenant_id character varying(32))");
            s.execute("CREATE SCHEMA clinic");
            appointmentTable(s, "clinic");
            s.execute("CREATE TABLE clinic.nokey (id uuid, note text)");
            s.execute("CREATE TABLE clinic.outbox_event (id uuid PRIMARY KEY, payload text)");
            s.execute("CREATE TABLE clinic.idempotency_key (scope text, idem_key text, PRIMARY KEY (scope, idem_key))");
        }
    }

    @Test
    @DisplayName("the publication lists exactly the allowlisted columns")
    void publicationListsExactlyTheAllowlistedColumns() throws SQLException {
        try (Connection c = superuser()) {
            publication(false, "id", "doctor_id", "starts_at").applyDatabase(c);

            assertThat(publishedColumns(c, "clinic", "appointment")).containsExactly("id", "doctor_id", "starts_at");
            assertThat(publishedColumns(c, "platform", "cdc_heartbeat")).containsExactly("id", "beat_at");
        }
    }

    @Test
    @DisplayName("the heartbeat is published and writable by the CDC login only")
    void heartbeatIsPublishedAndWritableByTheCdcLoginOnly() throws SQLException {
        try (Connection c = superuser()) {
            publication(false, "id", "doctor_id", "starts_at").applyDatabase(c);
        }
        try (Connection cdc = login(PASSWORD); Statement s = cdc.createStatement()) {
            assertThat(s.executeUpdate("UPDATE platform.cdc_heartbeat SET beat_at = now() WHERE id = 'main'")).isEqualTo(1);
            assertThatThrownBy(() -> s.executeUpdate("UPDATE clinic.appointment SET doctor_id = null"))
                    .hasMessageContaining("permission denied");
        }
    }

    @Test
    @DisplayName("the CDC login reads only the allowlisted columns")
    void cdcLoginReadsOnlyAllowlistedColumns() throws SQLException {
        try (Connection c = superuser()) {
            publication(false, "id", "doctor_id", "starts_at").applyDatabase(c);
        }
        try (Connection cdc = login(PASSWORD); Statement s = cdc.createStatement()) {
            s.executeQuery("SELECT id, doctor_id FROM clinic.appointment").close();
            assertThatThrownBy(() -> s.executeQuery("SELECT reason FROM clinic.appointment"))
                    .hasMessageContaining("permission denied");
        }
    }

    @Test
    @DisplayName("a table removed from the allowlist loses its grants")
    void removedTableLosesItsGrants() throws SQLException {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE clinic.visit (id uuid PRIMARY KEY, note text)");
            Allowlist both = new Allowlist(1, Map.of(
                    "appointment", new Allowlist.Table(List.of("id", "doctor_id"), List.of(), Map.of()),
                    "visit", new Allowlist.Table(List.of("id"), List.of(), Map.of())));
            new CdcPublication(both, settings(PASSWORD), false).applyDatabase(c);
            publication(false, "id", "doctor_id").applyDatabase(c);
        }
        try (Connection cdc = login(PASSWORD); Statement s = cdc.createStatement()) {
            s.executeQuery("SELECT id FROM clinic.appointment").close();
            assertThatThrownBy(() -> s.executeQuery("SELECT id FROM clinic.visit"))
                    .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("42501"));
        }
    }

    @Test
    @DisplayName("the CDC login has REPLICATION")
    void cdcLoginHasReplication() throws SQLException {
        try (Connection c = superuser()) {
            publication(false, "id", "doctor_id", "starts_at").applyDatabase(c);

            assertThat(exists(c, "SELECT 1 FROM pg_roles WHERE rolname = 'cdc_clinic' AND rolreplication AND rolcanlogin"))
                    .isTrue();
        }
    }

    @Test
    @DisplayName("a changed allowlist sets the new list on the next run")
    void reapplyAfterAllowlistChangeSetsTheNewList() throws SQLException {
        try (Connection c = superuser()) {
            publication(false, "id", "doctor_id", "starts_at").applyDatabase(c);
            publication(false, "id", "starts_at").applyDatabase(c);

            assertThat(publishedColumns(c, "clinic", "appointment")).containsExactly("id", "starts_at");
        }
        try (Connection cdc = login(PASSWORD); Statement s = cdc.createStatement()) {
            s.executeQuery("SELECT id, starts_at FROM clinic.appointment").close();
            assertThatThrownBy(() -> s.executeQuery("SELECT doctor_id FROM clinic.appointment"))
                    .hasMessageContaining("permission denied");
        }
    }

    @Test
    @DisplayName("a table without a primary key is refused, by name")
    void tableWithoutPrimaryKeyIsRefused() throws SQLException {
        Allowlist allowlist = new Allowlist(1, Map.of("nokey", new Allowlist.Table(List.of("id"), List.of(), Map.of())));
        try (Connection c = superuser()) {
            assertThatThrownBy(() -> new CdcPublication(allowlist, settings(PASSWORD), false).applyDatabase(c))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("clinic.nokey");
        }
    }

    @Test
    @DisplayName("a blank password is refused")
    void blankPasswordIsRefused() throws SQLException {
        try (Connection c = superuser()) {
            assertThatThrownBy(() -> new CdcPublication(allowlist("id"), settings(" "), false).applyDatabase(c))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("ANALYTICS_CDC_PASSWORD");
        }
    }

    @Test
    @DisplayName("tenant schemas are published and granted")
    void tenantSchemasArePublishedAndGranted() throws SQLException {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            enableHeartbeatRowSecurity(s);
            for (String schema : List.of("t_acme", "t_north_east")) {
                s.execute("CREATE SCHEMA " + schema);
                appointmentTable(s, schema);
            }
            publication(true, "id", "doctor_id", "starts_at").applyDatabase(c);

            assertThat(publishedColumns(c, "t_acme", "appointment")).containsExactly("id", "doctor_id", "starts_at");
            assertThat(publishedColumns(c, "t_north_east", "appointment")).containsExactly("id", "doctor_id", "starts_at");
            assertThat(exists(c, "SELECT 1 FROM pg_publication_tables WHERE schemaname = 'clinic'")).isFalse();
        }
        try (Connection cdc = login(PASSWORD); Statement s = cdc.createStatement()) {
            s.executeQuery("SELECT id FROM t_north_east.appointment").close();
            assertThat(s.executeUpdate("UPDATE platform.cdc_heartbeat SET beat_at = now() WHERE id = 'main'")).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("a new tenant's tables are published before the call returns")
    void tenantTablesArePublishedBeforeTheStepReturns() throws SQLException {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            publication(true, "id", "doctor_id", "starts_at").applyDatabase(c);
            s.execute("CREATE SCHEMA t_new");
            appointmentTable(s, "t_new");

            publication(true, "id", "doctor_id", "starts_at").applyTenantSchema(c, "new", "t_new");

            assertThat(publishedColumns(c, "t_new", "appointment")).containsExactly("id", "doctor_id", "starts_at");
        }
        try (Connection cdc = login(PASSWORD); Statement s = cdc.createStatement()) {
            s.executeQuery("SELECT id FROM t_new.appointment").close();
        }
    }

    @Test
    @DisplayName("applying a tenant schema twice is harmless")
    void applyTenantSchemaTwiceIsHarmless() throws SQLException {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            publication(true, "id", "doctor_id", "starts_at").applyDatabase(c);
            s.execute("CREATE SCHEMA t_new");
            appointmentTable(s, "t_new");
            CdcPublication publication = publication(true, "id", "doctor_id", "starts_at");

            publication.applyTenantSchema(c, "new", "t_new");
            publication.applyTenantSchema(c, "new", "t_new");

            assertThat(publishedColumns(c, "t_new", "appointment")).containsExactly("id", "doctor_id", "starts_at");
        }
    }

    @Test
    @DisplayName("infrastructure tables are never published")
    void infrastructureTablesAreNeverPublished() throws SQLException {
        try (Connection c = superuser()) {
            publication(false, "id", "doctor_id", "starts_at").applyDatabase(c);

            assertThat(exists(c, "SELECT 1 FROM pg_publication_tables WHERE tablename IN ('outbox_event', 'idempotency_key')"))
                    .isFalse();
        }
    }

    private static CdcPublication publication(boolean tenancy, String... columns) {
        return new CdcPublication(allowlist(columns), settings(PASSWORD), tenancy);
    }

    private static Allowlist allowlist(String... columns) {
        return new Allowlist(1, Map.of("appointment", new Allowlist.Table(List.of(columns), List.of(), Map.of())));
    }

    private static CdcSettings settings(String password) {
        return new CdcSettings(true, "clinic", "clinic", "main", password, "attribute");
    }

    private static void appointmentTable(Statement s, String schema) throws SQLException {
        s.execute("CREATE TABLE " + schema + ".appointment (id uuid PRIMARY KEY, doctor_id uuid, reason text,"
                + " starts_at timestamptz)");
    }

    /** The contract's tenancy state of the heartbeat: row security on, tenant policy only. */
    private static void enableHeartbeatRowSecurity(Statement s) throws SQLException {
        s.execute("ALTER TABLE platform.cdc_heartbeat ENABLE ROW LEVEL SECURITY");
        s.execute("CREATE POLICY cdc_heartbeat_tenant ON platform.cdc_heartbeat"
                + " USING (current_setting('app.tenant', true) IN (tenant_id, '*'))");
    }

    private static List<String> publishedColumns(Connection c, String schema, String table) throws SQLException {
        try (var ps = c.prepareStatement("SELECT attnames FROM pg_publication_tables"
                + " WHERE pubname = ? AND schemaname = ? AND tablename = ?")) {
            ps.setString(1, PUBLICATION);
            ps.setString(2, schema);
            ps.setString(3, table);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("%s.%s is in the publication", schema, table).isTrue();
                List<String> names = new ArrayList<>();
                for (Object name : (Object[]) rs.getArray(1).getArray()) {
                    names.add(name.toString());
                }
                return names;
            }
        }
    }

    private static boolean exists(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            return rs.next();
        }
    }

    private static Connection superuser() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static Connection login(String password) throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), "cdc_clinic", password);
    }
}

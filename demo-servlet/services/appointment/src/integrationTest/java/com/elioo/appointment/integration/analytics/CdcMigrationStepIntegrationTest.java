package com.elioo.appointment.integration.analytics;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.elioo.appointment.core.analytics.Allowlist;
import com.elioo.appointment.core.analytics.CdcMigrationStep;
import com.elioo.appointment.core.analytics.CdcSettings;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * The migrate step (P52) against a real Postgres: what {@code MigrationStep} callers see, with no Spring context. The
 * superuser stands in for the migrator, on a fresh connection with auto-commit on, as the migrate run hands it over.
 */
@Testcontainers
@DisplayName("CdcMigrationStep")
class CdcMigrationStepIntegrationTest {

    private static final String PASSWORD = "cdc-secret";
    private static final String PLATFORM_ALIAS = "shared-1";

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine")
            .withCommand("postgres", "-c", "wal_level=logical");

    private final Logger stepLog = (Logger) LoggerFactory.getLogger(CdcMigrationStep.class);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

    @BeforeEach
    void cleanDatabase() throws SQLException {
        logged.start();
        stepLog.addAppender(logged);
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute("DROP PUBLICATION IF EXISTS analytics_clinic");
            for (String schema : List.of("clinic", "platform", "t_new")) {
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
        }
    }

    @AfterEach
    void detach() {
        stepLog.detachAppender(logged);
    }

    @Test
    @DisplayName("without an allowlist it says so at INFO and changes nothing")
    void withoutAnAllowlistNothingIsPublished() throws SQLException {
        CdcMigrationStep step = new CdcMigrationStep(Optional.empty(), settings(), false, "");
        try (Connection c = superuser()) {
            step.afterDatabase(c, "main");
            step.afterTenantSchema(c, "new", "t_new");

            assertThat(exists(c, "SELECT 1 FROM pg_publication WHERE pubname = 'analytics_clinic'")).isFalse();
            assertThat(exists(c, "SELECT 1 FROM pg_roles WHERE rolname = 'cdc_clinic'")).isFalse();
            assertThat(exists(c, "SELECT 1 FROM platform.cdc_heartbeat")).isFalse();
        }
        assertThat(logged.list).hasSize(1);
        assertThat(logged.list.get(0).getLevel()).isEqualTo(Level.INFO);
        assertThat(logged.list.get(0).getFormattedMessage()).isEqualTo("no analytics allowlist: nothing published");
    }

    @Test
    @DisplayName("without tenancy the database step creates the publication and the login, heartbeat id main")
    void singleTenantDatabaseStepPublishes() throws SQLException {
        CdcMigrationStep step = new CdcMigrationStep(Optional.of(allowlist()), settings(), false, "");
        try (Connection c = superuser()) {
            step.afterDatabase(c, "main");

            assertThat(exists(c, "SELECT 1 FROM pg_publication_tables WHERE pubname = 'analytics_clinic'"
                    + " AND schemaname = 'clinic' AND tablename = 'appointment'")).isTrue();
            assertThat(exists(c, "SELECT 1 FROM pg_roles WHERE rolname = 'cdc_clinic' AND rolcanlogin")).isTrue();
            assertThat(heartbeatIds(c)).containsExactly("main");
        }
    }

    @Test
    @DisplayName("with tenancy the platform alias is main and every other alias keeps its own heartbeat id")
    void tenancyAliasesChooseTheHeartbeatId() throws SQLException {
        CdcMigrationStep step = new CdcMigrationStep(Optional.of(allowlist()), settings(), true, PLATFORM_ALIAS);
        try (Connection c = superuser()) {
            step.afterDatabase(c, PLATFORM_ALIAS);
            step.afterDatabase(c, "north-db");

            assertThat(heartbeatIds(c)).containsExactly("main", "north-db");
        }
    }

    @Test
    @DisplayName("with tenancy a new tenant's table is published before the step returns")
    void tenantTablesArePublishedBeforeTheStepReturns() throws SQLException {
        CdcMigrationStep step = new CdcMigrationStep(Optional.of(allowlist()), settings(), true, PLATFORM_ALIAS);
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            step.afterDatabase(c, PLATFORM_ALIAS);
            s.execute("CREATE SCHEMA t_new");
            appointmentTable(s, "t_new");

            step.afterTenantSchema(c, "new", "t_new");

            assertThat(exists(c, "SELECT 1 FROM pg_publication_tables WHERE pubname = 'analytics_clinic'"
                    + " AND schemaname = 't_new' AND tablename = 'appointment'")).isTrue();
        }
    }

    private static Allowlist allowlist() {
        return new Allowlist(1, Map.of("appointment",
                new Allowlist.Table(List.of("id", "doctor_id", "starts_at"), List.of(), Map.of())));
    }

    private static CdcSettings settings() {
        return new CdcSettings(true, "clinic", "clinic", "main", PASSWORD, "attribute");
    }

    private static void appointmentTable(Statement s, String schema) throws SQLException {
        s.execute("CREATE TABLE " + schema + ".appointment (id uuid PRIMARY KEY, doctor_id uuid, reason text,"
                + " starts_at timestamptz)");
    }

    private static List<String> heartbeatIds(Connection c) throws SQLException {
        List<String> ids = new java.util.ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT id FROM platform.cdc_heartbeat ORDER BY id")) {
            while (rs.next()) {
                ids.add(rs.getString(1));
            }
        }
        return ids;
    }

    private static boolean exists(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            return rs.next();
        }
    }

    private static Connection superuser() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}

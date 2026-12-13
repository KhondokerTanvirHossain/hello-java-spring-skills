package com.elioo.analytics.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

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
 * A database made before {@code raw.appointment_doctor.specialty} was widened from 64 to 80 characters starts on
 * today's changelog (F95, GUIDE §10). The create changeset was edited after databases had applied it, so it carries
 * {@code --validCheckSum:} with the checksum those databases hold; this test is what proves that value. It applies the
 * changelog as it was then ({@code changelog-before-widening/}, the create changeset's old text under its own path),
 * checks the checksum Liquibase stored is the one the changeset lists, then applies today's changelog on the same
 * database: a wrong value would fail its validation. Plain JDBC on a real Postgres, as the migrator, like
 * {@code AnalyticsSchemaIntegrationTest}.
 */
@Testcontainers
@DisplayName("Analytics changelog upgrade")
class AnalyticsChangelogUpgradeIntegrationTest {

    private static final String OLD_MASTER = "changelog-before-widening/db.changelog-master.yaml";
    private static final String MASTER = "db/changelog/db.changelog-master.yaml";
    private static final Path INIT_SCRIPT = Path.of("src/test/resources/analytics/init-analytics.sql");
    private static final String DATABASE = "analytics";
    private static final String DOCTOR_TABLE = "2026-11-21-create-raw-appointment-doctor-table";
    /** The checksum create-raw-appointment-doctor-table.sql lists in its --validCheckSum line. */
    private static final String EARLIER_CHECKSUM = "9:1134fc19a51701dee2c02fa21c57375c";

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName(DATABASE);

    @Test
    @DisplayName("a database that applied specialty at 64 characters validates on today's changelog and is widened to 80")
    void databaseMadeBeforeTheWideningUpgrades() throws Exception {
        try (Connection c = connect(POSTGRES.getUsername(), POSTGRES.getPassword()); Statement s = c.createStatement()) {
            s.execute(Files.readString(INIT_SCRIPT));
        }
        migrate(OLD_MASTER);
        try (Connection c = connect("migrator_analytics", "migrator_analytics")) {
            assertThat(scalar(c, "SELECT md5sum FROM databasechangelog WHERE id = '" + DOCTOR_TABLE + "'"))
                    .as("the checksum a database made then holds, which the changeset lists").isEqualTo(EARLIER_CHECKSUM);
            assertThat(specialtyType(c)).isEqualTo("character varying(64)");
        }

        migrate(MASTER);

        try (Connection c = connect("migrator_analytics", "migrator_analytics")) {
            assertThat(specialtyType(c)).isEqualTo("character varying(80)");
            assertThat(scalar(c, "SELECT count(*) FROM databasechangelog WHERE id = '" + DOCTOR_TABLE + "'"
                    + " AND exectype = 'EXECUTED' AND orderexecuted <= 10"))
                    .as("the create changeset is not run again").isEqualTo("1");
            assertThat(scalar(c, "SELECT count(*) FROM databasechangelog"
                    + " WHERE id = '2026-11-21-widen-raw-appointment-doctor-specialty'")).isEqualTo("1");
        }
    }

    /** Runs a changelog as the migrator, context single, on its own connection: closing Liquibase closes it. */
    private static void migrate(String master) throws Exception {
        try (Connection c = connect("migrator_analytics", "migrator_analytics")) {
            Database db = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(c));
            try (Liquibase liquibase = new Liquibase(master, new ClassLoaderResourceAccessor(), db)) {
                liquibase.update(new Contexts("single"), new LabelExpression());
            }
        }
    }

    private static String specialtyType(Connection c) throws SQLException {
        return scalar(c, "SELECT format_type(a.atttypid, a.atttypmod) FROM pg_attribute a"
                + " WHERE a.attrelid = 'raw.appointment_doctor'::regclass AND a.attname = 'specialty'");
    }

    private static String scalar(Connection c, String sql) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).as(sql).isTrue();
            return rs.getString(1);
        }
    }

    private static Connection connect(String login, String password) throws SQLException {
        String url = "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432) + "/" + DATABASE;
        return DriverManager.getConnection(url, login, password);
    }
}

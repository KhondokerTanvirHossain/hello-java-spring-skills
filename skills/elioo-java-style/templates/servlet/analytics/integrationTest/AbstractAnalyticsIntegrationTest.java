package {{root}}.integration.{{feature}};

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.test.context.TestPropertySource;

import {{root}}.integration.AbstractIntegrationTest;

/**
 * Base of the analytics integration tests (P52). The service runs as {@code app_analytics} against a database whose
 * schema the migrator built (the base wires both logins); raw rows are written as {@code sink_analytics}, which is
 * how the Debezium sink writes them. The base empties the raw and report tables before each test: the kit's own
 * cleanup sweeps the service's schema only.
 *
 * <p>The pool waits one second for a connection, so the database-down test answers quickly.
 */
@TestPropertySource(properties = "spring.datasource.hikari.connection-timeout=1000")
abstract class AbstractAnalyticsIntegrationTest extends AbstractIntegrationTest {

    protected static final String REPORT = "report.appointments_per_doctor_day";
    protected static final String SOURCE_ROWS = "report.appointments_per_doctor_day_src";
    protected static final UUID DOCTOR_A = UUID.fromString("00000000-0000-7000-8000-00000000000a");
    protected static final UUID DOCTOR_B = UUID.fromString("00000000-0000-7000-8000-00000000000b");
    protected static final Instant DEC_10_9AM = Instant.parse("2026-12-10T09:00:00Z");

    protected final RawRows raw = new RawRows(POSTGRES.getJdbcUrl());

    @BeforeEach
    void emptyRawAndReport() {
        for (String table : List.of(REPORT, SOURCE_ROWS, "report.refresh_state", RawRows.APPOINTMENT, RawRows.HEARTBEAT,
                "raw.{{source_context}}_doctor")) {
            jdbcClient.sql("DELETE FROM " + table).update();
        }
    }

    /** The report's rows as {@code day doctor count}, in key order. */
    protected List<String> reportRows() {
        return jdbcClient.sql("SELECT day, doctor_id, appointments FROM " + REPORT + " ORDER BY day, doctor_id")
                .query((rs, rowNum) -> rs.getObject("day", LocalDate.class) + " " + rs.getObject("doctor_id", UUID.class)
                        + " " + rs.getInt("appointments"))
                .list();
    }

    protected static String reportRow(String day, UUID doctor, int appointments) {
        return day + " " + doctor + " " + appointments;
    }

    /** A plain JDBC connection of one of the database's logins (both passwords equal the login name). */
    protected static Connection connectAs(String login) throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), login, login);
    }
}

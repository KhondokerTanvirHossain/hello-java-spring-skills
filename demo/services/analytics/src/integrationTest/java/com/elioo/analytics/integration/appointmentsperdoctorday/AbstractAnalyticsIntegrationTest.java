package com.elioo.analytics.integration.appointmentsperdoctorday;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.test.context.TestPropertySource;

import com.elioo.analytics.integration.AbstractIntegrationTest;
import com.elioo.analytics.integration.TestTenancy;

/**
 * Base of the analytics integration tests (P52). The service runs as {@code app_analytics} against a database whose
 * schema the migrator built (the base wires both logins); raw rows are written as {@code sink_analytics}, which is
 * how the Debezium sink writes them. The base empties the raw and report tables before each test, through the tests'
 * own superuser connection ({@code testData}): the kit's own cleanup sweeps the service's schema only, and with tenancy
 * the app login sees no row without an {@code app.tenant}.
 *
 * <p>With tenancy the raw rows carry a tenant: {@link RawRows} writes the default caller's tenant ({@code TestTenancy})
 * unless a test names another ({@link RawRows#forTenant}). Without it they carry none, and every test is the same.
 *
 * <p>The routes are the service's own (the test profile's default makes every route a tenant route): the viewer's is a
 * tenant route, the admin's a platform route, as in {@code analytics.properties}; the kit's public probe route stays a
 * platform route. Without tenancy the two properties are not read.
 *
 * <p>The pool waits one second for a connection, so the database-down test answers quickly.
 */
@TestPropertySource(properties = {
        "spring.r2dbc.pool.max-acquire-time=1s",
        "elioo.tenancy.tenant-routes=/api/v1/analytics/analytics-viewer/**",
        "elioo.tenancy.platform-routes=/api/v1/analytics/analytics-admin/**,/api/v1/*/public/**"})
abstract class AbstractAnalyticsIntegrationTest extends AbstractIntegrationTest {

    protected static final String REPORT = "report.appointments_per_doctor_day";
    protected static final String SOURCE_ROWS = "report.appointments_per_doctor_day_src";
    protected static final UUID DOCTOR_A = UUID.fromString("00000000-0000-7000-8000-00000000000a");
    protected static final UUID DOCTOR_B = UUID.fromString("00000000-0000-7000-8000-00000000000b");
    protected static final Instant DEC_10_9AM = Instant.parse("2026-12-10T09:00:00Z");
    /**
     * The raw and report tables emptied before each test: by this base, and by a test of the layer that cannot extend it
     * ({@code TenantRemovedIntegrationTest}).
     */
    protected static final List<String> EMPTIED_TABLES = List.of(REPORT, SOURCE_ROWS, "report.refresh_state",
            RawRows.APPOINTMENT, RawRows.HEARTBEAT, "raw.appointment_doctor");

    protected final RawRows raw = new RawRows(POSTGRES.getJdbcUrl(), TestTenancy.defaultTenant().orElse(null));

    @BeforeEach
    void emptyRawAndReport() {
        for (String table : EMPTIED_TABLES) {
            testData.sql("DELETE FROM " + table).then().block();
        }
    }

    /** The report's rows as {@code day doctor count}, in key order. */
    protected List<String> reportRows() {
        return testData.sql("SELECT day, doctor_id, appointments FROM " + REPORT + " ORDER BY day, doctor_id")
                .map(row -> row.get("day", LocalDate.class) + " " + row.get("doctor_id", UUID.class)
                        + " " + row.get("appointments", Integer.class))
                .all().collectList().block();
    }

    /** The source rows the refresh counted, as {@code day doctor id}, in key order. */
    protected List<String> sourceRows() {
        return testData.sql("SELECT day, doctor_id, id FROM " + SOURCE_ROWS + " ORDER BY day, doctor_id, id")
                .map(row -> row.get("day", LocalDate.class) + " " + row.get("doctor_id", UUID.class)
                        + " " + row.get("id", UUID.class))
                .all().collectList().block();
    }

    /** A plain JDBC connection of one of the database's logins (both passwords equal the login name). */
    protected static Connection connectAs(String login) throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), login, login);
    }

    protected static String reportRow(String day, UUID doctor, int appointments) {
        return day + " " + doctor + " " + appointments;
    }
}

package {{root}}.integration.{{feature}};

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
@TestPropertySource(properties = "spring.r2dbc.pool.max-acquire-time=1s")
abstract class AbstractAnalyticsIntegrationTest extends AbstractIntegrationTest {

    protected static final String REPORT = "report.appointments_per_doctor_day";
    protected static final UUID DOCTOR_A = UUID.fromString("00000000-0000-7000-8000-00000000000a");
    protected static final UUID DOCTOR_B = UUID.fromString("00000000-0000-7000-8000-00000000000b");
    protected static final Instant DEC_10_9AM = Instant.parse("2026-12-10T09:00:00Z");

    protected final RawRows raw = new RawRows(POSTGRES.getJdbcUrl());

    @BeforeEach
    void emptyRawAndReport() {
        for (String table : List.of("report.appointments_per_doctor_day", "report.appointments_per_doctor_day_src",
                "report.refresh_state", RawRows.APPOINTMENT, RawRows.HEARTBEAT, "raw.{{source_context}}_doctor")) {
            databaseClient.sql("DELETE FROM " + table).then().block();
        }
    }

    /** The report's rows as {@code day doctor count}, in key order. */
    protected List<String> reportRows() {
        return databaseClient.sql("SELECT day, doctor_id, appointments FROM " + REPORT + " ORDER BY day, doctor_id")
                .map(row -> row.get("day", LocalDate.class) + " " + row.get("doctor_id", UUID.class)
                        + " " + row.get("appointments", Integer.class))
                .all().collectList().block();
    }

    protected static String reportRow(String day, UUID doctor, int appointments) {
        return day + " " + doctor + " " + appointments;
    }
}

package com.elioo.analytics.integration.appointmentsperdoctorday;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.elioo.analytics.appointmentsperdoctorday.application.port.in.RefreshReportUseCase;
import com.elioo.analytics.core.util.exception.AppException;
import com.elioo.analytics.core.validation.ErrorCode;

import io.micrometer.core.instrument.MeterRegistry;
import reactor.core.publisher.Mono;

/**
 * The incremental refresh (P52, R12) on real Postgres: raw rows written as the sink writes them, the refresh run
 * as the service's own login, the report read back. Each test starts with empty raw and report tables.
 */
@DisplayName("Appointments per doctor and day: the refresh")
class AppointmentsPerDoctorDayRefreshIntegrationTest extends AbstractAnalyticsIntegrationTest {

    private static final String FAILURES = "elioo.analytics.report.refresh.failures";
    private static final String LOCK = "SELECT pg_advisory_lock(hashtext('report.appointments_per_doctor_day'))";
    private static final String UNLOCK = "SELECT pg_advisory_unlock(hashtext('report.appointments_per_doctor_day'))";

    @Autowired
    private RefreshReportUseCase refresh;

    @Autowired
    private MeterRegistry meters;

    private int refreshed() {
        Integer changed = refresh.refresh().block();
        assertThat(changed).isNotNull();
        return changed;
    }

    private Instant watermark() {
        return testData.sql("SELECT watermark FROM report.refresh_state WHERE report = 'appointments-per-doctor-day'")
                .map(row -> row.get("watermark", Instant.class)).one().block();
    }

    @Test
    @DisplayName("a booking counts on its UTC day")
    void bookingCountsOnItsDay() {
        raw.appointment(UUID.randomUUID(), DOCTOR_A, "CONFIRMED", DEC_10_9AM);

        assertThat(refreshed()).isEqualTo(1);

        assertThat(reportRows()).containsExactly(reportRow("2026-12-10", DOCTOR_A, 1));
    }

    @Test
    @DisplayName("a row with no doctor or no start time counts nowhere and does not break the refresh")
    void rowWithoutDoctorOrStartDoesNotBreakTheRefresh() {
        raw.appointmentWithoutDoctorOrStart(UUID.randomUUID(), "CONFIRMED");
        raw.appointment(UUID.randomUUID(), DOCTOR_A, "CONFIRMED", DEC_10_9AM);

        assertThat(refreshed()).isEqualTo(1);
        assertThat(refreshed()).isZero();

        assertThat(reportRows()).containsExactly(reportRow("2026-12-10", DOCTOR_A, 1));
    }

    @Test
    @DisplayName("a reschedule moves the count to the new day")
    void rescheduleMovesTheCount() {
        UUID id = UUID.randomUUID();
        raw.appointment(id, DOCTOR_A, "CONFIRMED", DEC_10_9AM);
        refreshed();

        raw.appointment(id, DOCTOR_A, "CONFIRMED", Instant.parse("2026-12-11T09:00:00Z"));
        refreshed();

        assertThat(reportRows()).containsExactly(reportRow("2026-12-11", DOCTOR_A, 1));
    }

    @Test
    @DisplayName("a cancelled or declined appointment is not counted, and a cancel removes the count")
    void cancelRemovesTheCount() {
        UUID kept = UUID.randomUUID();
        UUID cancelled = UUID.randomUUID();
        raw.appointment(kept, DOCTOR_A, "CONFIRMED", DEC_10_9AM);
        raw.appointment(cancelled, DOCTOR_B, "CONFIRMED", DEC_10_9AM);
        raw.appointment(UUID.randomUUID(), DOCTOR_B, "DECLINED", DEC_10_9AM);
        refreshed();
        assertThat(reportRows()).containsExactly(
                reportRow("2026-12-10", DOCTOR_A, 1), reportRow("2026-12-10", DOCTOR_B, 1));

        raw.appointment(cancelled, DOCTOR_B, "CANCELLED", DEC_10_9AM);
        refreshed();

        assertThat(reportRows()).containsExactly(reportRow("2026-12-10", DOCTOR_A, 1));
    }

    @Test
    @DisplayName("a hard delete at the source removes the count")
    void hardDeleteRemovesTheCount() {
        UUID id = UUID.randomUUID();
        raw.appointment(id, DOCTOR_A, "CONFIRMED", DEC_10_9AM);
        refreshed();
        assertThat(reportRows()).hasSize(1);

        raw.hardDelete(id);
        refreshed();

        assertThat(reportRows()).isEmpty();
    }

    @Test
    @DisplayName("a row that reaches the refresh within the two-minute overlap is counted; one older than it is not")
    void lateIngestedRowWithinOverlapIsCounted() {
        raw.appointment(UUID.randomUUID(), DOCTOR_A, "CONFIRMED", DEC_10_9AM);
        refreshed();
        Instant watermark = watermark();

        raw.appointmentIngestedAt(UUID.randomUUID(), DOCTOR_B, "CONFIRMED", DEC_10_9AM, watermark.minusSeconds(90));
        raw.appointmentIngestedAt(UUID.randomUUID(), DOCTOR_B, "CONFIRMED", Instant.parse("2026-12-11T09:00:00Z"),
                watermark.minusSeconds(150));
        refreshed();

        assertThat(reportRows()).containsExactly(
                reportRow("2026-12-10", DOCTOR_A, 1), reportRow("2026-12-10", DOCTOR_B, 1));
    }

    @Test
    @DisplayName("a row committed after a later one is still counted by the next run")
    void rowCommittedLateIsCounted() throws SQLException {
        try (Connection open = raw.openTransaction()) {
            raw.appointmentIn(open, UUID.randomUUID(), DOCTOR_A, "CONFIRMED", DEC_10_9AM);
            raw.appointment(UUID.randomUUID(), DOCTOR_B, "CONFIRMED", DEC_10_9AM);
            refreshed();
            assertThat(reportRows()).containsExactly(reportRow("2026-12-10", DOCTOR_B, 1));

            open.commit();
        }

        refreshed();

        assertThat(reportRows()).containsExactly(
                reportRow("2026-12-10", DOCTOR_A, 1), reportRow("2026-12-10", DOCTOR_B, 1));
    }

    @Test
    @DisplayName("a second refresh with nothing new changes nothing")
    void secondRefreshIsIdempotent() {
        raw.appointment(UUID.randomUUID(), DOCTOR_A, "CONFIRMED", DEC_10_9AM);
        raw.appointment(UUID.randomUUID(), DOCTOR_A, "CONFIRMED", DEC_10_9AM);
        assertThat(refreshed()).isEqualTo(1);
        List<String> first = reportRows();

        assertThat(refreshed()).isZero();

        assertThat(reportRows()).isEqualTo(first).containsExactly(reportRow("2026-12-10", DOCTOR_A, 2));
    }

    @Test
    @DisplayName("a refresh that finds another one running changes nothing; once that one ends, the next does the work")
    void concurrentRefreshRunsOnce() throws SQLException {
        raw.manyAppointments(DOCTOR_A, DEC_10_9AM, 300);

        try (Connection other = connectAs("app_analytics"); Statement held = other.createStatement()) {
            held.execute(LOCK);
            try {
                assertThat(refreshed()).isZero();
                assertThat(reportRows()).isEmpty();
                assertThat(sourceRows()).isEmpty();
            } finally {
                held.execute(UNLOCK);
            }
        }

        assertThat(refreshed()).isEqualTo(30);
        assertThat(testData.sql("SELECT sum(appointments) AS n FROM " + REPORT)
                .map(row -> row.get("n", Long.class)).one().block()).isEqualTo(300L);
    }

    @Test
    @DisplayName("a refresh that fails halfway keeps the last good table and is counted")
    void failedRefreshKeepsLastGoodTable() throws SQLException {
        raw.appointment(UUID.randomUUID(), DOCTOR_A, "CONFIRMED", DEC_10_9AM);
        refreshed();
        List<String> lastGood = reportRows();
        List<String> lastGoodSource = sourceRows();
        Instant lastWatermark = watermark();
        double failuresBefore = failures();
        raw.appointment(UUID.randomUUID(), DOCTOR_B, "CONFIRMED", DEC_10_9AM);

        // The run's last statement moves the watermark; a trigger that raises there fails it after the source rows and
        // the report were written. The migrator owns report.*, so it may add the trigger (and must drop it again).
        try (Connection migrator = connectAs("migrator_analytics"); Statement ddl = migrator.createStatement()) {
            ddl.execute("""
                    CREATE FUNCTION report.refuse_state() RETURNS trigger LANGUAGE plpgsql AS
                    $$ BEGIN RAISE EXCEPTION 'forced failure after the report was written'; END $$""");
            ddl.execute("CREATE TRIGGER refuse_state BEFORE INSERT OR UPDATE ON report.refresh_state "
                    + "FOR EACH ROW EXECUTE FUNCTION report.refuse_state()");
            try {
                Throwable failure = refreshFailure();
                assertThat(failure).isInstanceOfSatisfying(AppException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.DATABASE_ERROR));
            } finally {
                ddl.execute("DROP TRIGGER refuse_state ON report.refresh_state");
                ddl.execute("DROP FUNCTION report.refuse_state()");
            }
        }

        assertThat(sourceRows()).isEqualTo(lastGoodSource);
        assertThat(reportRows()).isEqualTo(lastGood);
        assertThat(watermark()).isEqualTo(lastWatermark);
        assertThat(failures() - failuresBefore).isEqualTo(1.0);
        assertThat(refreshed()).isEqualTo(1);
        assertThat(reportRows()).hasSize(2);
    }

    private Throwable refreshFailure() {
        return refresh.refresh().timeout(Duration.ofSeconds(30)).then(Mono.<Throwable>empty())
                .onErrorResume(Mono::just).block();
    }

    private double failures() {
        var counter = meters.find(FAILURES).tag("report", "appointments-per-doctor-day").counter();
        return counter == null ? 0 : counter.count();
    }
}

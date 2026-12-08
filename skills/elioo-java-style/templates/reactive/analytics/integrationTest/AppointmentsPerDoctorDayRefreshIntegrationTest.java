package {{root}}.integration.{{feature}};

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import {{root}}.{{feature}}.application.port.in.RefreshReportUseCase;
import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;

import io.micrometer.core.instrument.MeterRegistry;
import reactor.core.publisher.Mono;

/**
 * The incremental refresh (P52, R12) on real Postgres: raw rows written as the sink writes them, the refresh run
 * as the service's own login, the report read back. Each test starts with empty raw and report tables.
 */
@DisplayName("Appointments per doctor and day: the refresh")
class AppointmentsPerDoctorDayRefreshIntegrationTest extends AbstractAnalyticsIntegrationTest {

    private static final String FAILURES = "elioo.analytics.report.refresh.failures";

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
        return databaseClient.sql("SELECT watermark FROM report.refresh_state WHERE report = 'appointments-per-doctor-day'")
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
            open.createStatement().execute("INSERT INTO " + RawRows.APPOINTMENT
                    + " (id, doctor_id, starts_at, status) VALUES ('" + UUID.randomUUID() + "', '" + DOCTOR_A
                    + "', '2026-12-10T09:00:00Z', 'CONFIRMED')");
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
    @DisplayName("two refreshes at once: one does the work, the other changes nothing, and the table is right")
    void concurrentRefreshRunsOnce() {
        raw.manyAppointments(DOCTOR_A, DEC_10_9AM, 3000);

        List<Integer> changed = Mono.zip(refresh.refresh(), refresh.refresh())
                .map(pair -> List.of(pair.getT1(), pair.getT2())).block();

        assertThat(changed).contains(0).hasSize(2);
        assertThat(changed.stream().mapToInt(Integer::intValue).sum()).isEqualTo(30);
        assertThat(databaseClient.sql("SELECT sum(appointments) AS n FROM " + REPORT)
                .map(row -> row.get("n", Long.class)).one().block()).isEqualTo(3000L);
    }

    @Test
    @DisplayName("a refresh that fails halfway keeps the last good table and is counted")
    void failedRefreshKeepsLastGoodTable() {
        raw.appointment(UUID.randomUUID(), DOCTOR_A, "CONFIRMED", DEC_10_9AM);
        refreshed();
        List<String> lastGood = reportRows();
        Instant lastWatermark = watermark();
        double failuresBefore = failures();

        raw.appointment(UUID.randomUUID(), DOCTOR_B, "CONFIRMED", DEC_10_9AM);
        raw.appointmentWithoutDoctor(UUID.randomUUID(), DEC_10_9AM);
        Throwable failure = refreshFailure();

        assertThat(failure).isInstanceOfSatisfying(AppException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.DATABASE_ERROR));
        assertThat(reportRows()).isEqualTo(lastGood);
        assertThat(watermark()).isEqualTo(lastWatermark);
        assertThat(failures() - failuresBefore).isEqualTo(1.0);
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

package com.elioo.analytics.appointmentsperdoctorday.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.elioo.analytics.appointmentsperdoctorday.application.port.out.AppointmentsPerDoctorDayPersistencePort;
import com.elioo.analytics.core.util.exception.AppException;
import com.elioo.analytics.core.validation.ErrorCode;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

@ExtendWith(MockitoExtension.class)
@DisplayName("RefreshReportService")
class RefreshReportServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-10T10:00:00Z");
    private static final String DURATION = "elioo.analytics.report.refresh.duration";
    private static final String FAILURES = "elioo.analytics.report.refresh.failures";
    private static final String REPORT = "appointments-per-doctor-day";

    @Mock
    private AppointmentsPerDoctorDayPersistencePort port;

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private RefreshReportService service() {
        return new RefreshReportService(port, Clock.fixed(NOW, ZoneOffset.UTC), meters);
    }

    @Test
    @DisplayName("hands the port the clock's now and answers the rows it changed, timed")
    void refreshesAndTimes() {
        when(port.refreshIncrementally(NOW)).thenReturn(Mono.just(3));

        StepVerifier.create(service().refresh()).expectNext(3).verifyComplete();

        assertThat(meters.get(DURATION).tag("report", REPORT).timer().count()).isEqualTo(1);
        assertThat(meters.get(FAILURES).tag("report", REPORT).counter().count()).isZero();
    }

    @Test
    @DisplayName("a failure is counted, timed, and passes through")
    void failureIsCounted() {
        when(port.refreshIncrementally(any())).thenReturn(Mono.error(new AppException(ErrorCode.DATABASE_ERROR)));

        StepVerifier.create(service().refresh())
                .expectErrorSatisfies(e -> assertThat(((AppException) e).getErrorCode()).isEqualTo(ErrorCode.DATABASE_ERROR))
                .verify();

        assertThat(meters.get(FAILURES).tag("report", REPORT).counter().count()).isEqualTo(1.0);
        assertThat(meters.get(DURATION).tag("report", REPORT).timer().count()).isEqualTo(1);
    }
}

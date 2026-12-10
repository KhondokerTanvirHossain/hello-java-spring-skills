package com.elioo.analytics.appointmentsperdoctorday.application.service;

import java.time.Clock;
import java.time.Instant;

import org.springframework.stereotype.Service;

import com.elioo.analytics.appointmentsperdoctorday.application.port.in.RefreshReportUseCase;
import com.elioo.analytics.appointmentsperdoctorday.application.port.out.AppointmentsPerDoctorDayPersistencePort;
import com.elioo.analytics.core.util.exception.ErrorCodes;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Implements {@link RefreshReportUseCase}: one incremental refresh, timed and counted (P52). A refresh that fails
 * rolled back in the port's transaction, so the report keeps its last good state; the failure counter is what an
 * alert reads. Logs follow GUIDE §7: DEBUG when nothing changed, INFO with the number of rows when something did,
 * DEBUG with the error code on a failure (the adapter logged it once, with the stack).
 */
@Service
@Slf4j
public class RefreshReportService implements RefreshReportUseCase {

    private static final String REPORT = "appointments-per-doctor-day";

    private final AppointmentsPerDoctorDayPersistencePort persistencePort;
    private final Clock clock;
    private final Timer duration;
    private final Counter failures;

    public RefreshReportService(AppointmentsPerDoctorDayPersistencePort persistencePort, Clock clock, MeterRegistry meters) {
        this.persistencePort = persistencePort;
        this.clock = clock;
        this.duration = Timer.builder("elioo.analytics.report.refresh.duration")
                .description("How long one incremental refresh of a report takes")
                .tag("report", REPORT).register(meters);
        this.failures = Counter.builder("elioo.analytics.report.refresh.failures")
                .description("Refreshes that failed and left the report as it was")
                .tag("report", REPORT).register(meters);
    }

    @Override
    public Mono<Integer> refresh() {
        return Mono.defer(() -> {
            Timer.Sample sample = Timer.start();
            Instant now = Instant.now(clock);
            return persistencePort.refreshIncrementally(now)
                    .doOnSuccess(changed -> {
                        if (changed != null && changed > 0) {
                            log.info("Report refreshed: report={}, rows={}", REPORT, changed);
                        } else {
                            log.debug("Report refreshed: report={}, rows=0", REPORT);
                        }
                    })
                    .doOnError(e -> {
                        failures.increment();
                        log.debug("Refreshing the report failed: report={}, error={}", REPORT, ErrorCodes.of(e));
                    })
                    .doFinally(signal -> sample.stop(duration));
        });
    }
}

package com.elioo.analytics.appointmentsperdoctorday.adapter.in.schedule;

import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.elioo.analytics.appointmentsperdoctorday.application.port.in.RefreshReportUseCase;
import com.elioo.analytics.core.migrate.NotMigrating;
import com.elioo.analytics.core.util.exception.ErrorCodes;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Refreshes the report every {@code elioo.analytics.refresh-interval} (P52, R12). A plain {@code void} method on the
 * scheduler's thread, calling the use case directly: the next run starts only after this one ends
 * ({@code fixedDelay}). Spring's {@code SimpleAsyncTaskScheduler} runs every {@code fixedDelay} task on its one
 * scheduler thread (fixed-delay semantics), so this job shares that thread with any other {@code fixedDelay} task; that
 * is why {@code RawLagGauge}'s poll is {@code fixedRate}, which the scheduler starts on a new virtual thread each time,
 * and a long refresh never delays it. A run that hangs is bounded by the persistence layer, whose transaction has a
 * timeout ({@code elioo.analytics.refresh-timeout-seconds}, default 120), so it cannot hold the scheduler thread for
 * ever. No other {@code fixedDelay} task may be added to the service without that in mind.
 *
 * <p>The first run is one interval after the start, so a new replica takes its connections before it works. A run
 * that fails was logged once by the persistence adapter, with its stack; here it is one WARN line, and the next
 * interval tries again.
 */
@Component
@NotMigrating
@EnableScheduling
@RequiredArgsConstructor
@Slf4j
public class ReportRefreshJob {

    private final RefreshReportUseCase refreshReportUseCase;

    @Scheduled(fixedDelayString = "${elioo.analytics.refresh-interval}",
            initialDelayString = "${elioo.analytics.refresh-interval}")
    public void run() {
        log.debug("Report refresh started");
        try {
            refreshReportUseCase.refresh();
        } catch (RuntimeException e) {
            log.warn("Report refresh failed, the next interval tries again: error={}", ErrorCodes.of(e));
        }
    }
}

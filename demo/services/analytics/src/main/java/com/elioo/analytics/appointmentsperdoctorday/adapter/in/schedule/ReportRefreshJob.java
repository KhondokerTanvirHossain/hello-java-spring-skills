package com.elioo.analytics.appointmentsperdoctorday.adapter.in.schedule;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.elioo.analytics.appointmentsperdoctorday.application.port.in.RefreshReportUseCase;
import com.elioo.analytics.core.migrate.NotMigrating;
import com.elioo.analytics.core.util.exception.ErrorCodes;

import lombok.extern.slf4j.Slf4j;
import reactor.core.scheduler.Schedulers;

/**
 * Refreshes the report every {@code elioo.analytics.refresh-interval} (P52, R12). A plain {@code void} method on the
 * scheduler's thread: it subscribes to the use case on a bounded-elastic thread and waits for the result, so the next
 * run starts only after this one ends ({@code fixedDelay}). This class, a job of {@code adapter/in/schedule}, is with
 * the messaging listeners the one place a reactive service calls {@code block()}.
 *
 * <p>The wait is bounded twice. The persistence adapter cancels a run that has not ended after
 * {@code elioo.analytics.refresh-timeout-seconds} (default 120): its transaction rolls back and the failure is counted.
 * The job's own {@code block(Duration)} gives up ten seconds later whatever happened, so the scheduler thread is always
 * free again. While it waits the job holds
 * one scheduler thread; {@code RawLagGauge}'s poll is {@code fixedRate} and the service sets two scheduler threads
 * ({@code spring.task.scheduling.pool.size} in {@code analytics.properties}), so the poll never queues behind a
 * refresh. Another task that waits on the scheduler would need a thread of its own.
 *
 * <p>The first run is one interval after the start, so a new replica takes its connections before it works. A run
 * that fails was logged once by the persistence adapter, with its stack; here it is one WARN line, and the next
 * interval tries again.
 */
@Component
@NotMigrating
@EnableScheduling
@Slf4j
public class ReportRefreshJob {

    /** What the job waits beyond the refresh's own timeout, for the rollback it triggers. */
    private static final Duration GRACE = Duration.ofSeconds(10);

    private final RefreshReportUseCase refreshReportUseCase;
    private final Duration wait;

    public ReportRefreshJob(RefreshReportUseCase refreshReportUseCase,
                            @Value("${elioo.analytics.refresh-timeout-seconds:120}") long timeoutSeconds) {
        this.refreshReportUseCase = refreshReportUseCase;
        this.wait = Duration.ofSeconds(timeoutSeconds).plus(GRACE);
    }

    @Scheduled(fixedDelayString = "${elioo.analytics.refresh-interval}",
            initialDelayString = "${elioo.analytics.refresh-interval}")
    public void run() {
        log.debug("Report refresh started");
        try {
            refreshReportUseCase.refresh().subscribeOn(Schedulers.boundedElastic()).block(wait);
        } catch (RuntimeException e) {
            log.warn("Report refresh failed, the next interval tries again: error={}", ErrorCodes.of(e));
        }
    }
}

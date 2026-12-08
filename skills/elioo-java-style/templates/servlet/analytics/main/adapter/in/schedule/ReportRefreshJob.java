package {{root}}.{{feature}}.adapter.in.schedule;

import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import {{root}}.{{feature}}.application.port.in.RefreshReportUseCase;
import {{root}}.core.util.exception.ErrorCodes;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Refreshes the report every {@code elioo.analytics.refresh-interval} (P52, R12). A plain {@code void} method on the
 * scheduler's thread, calling the use case directly: the next run starts only after this one ends
 * ({@code fixedDelay}). The service runs on virtual threads ({@code spring.threads.virtual.enabled}), so Boot's
 * scheduler gives every run its own virtual thread: a refresh that takes long never delays {@code RawLagGauge}'s
 * poll. A run that hangs is bounded by the persistence layer, whose transaction has a timeout
 * ({@code elioo.analytics.refresh-timeout-seconds}, default 120).
 *
 * <p>The first run is one interval after the start, so a new replica takes its connections before it works. A run
 * that fails was logged once by the persistence adapter, with its stack; here it is one WARN line, and the next
 * interval tries again.
 */
@Component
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

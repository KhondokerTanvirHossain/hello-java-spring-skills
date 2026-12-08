package {{root}}.{{feature}}.adapter.in.schedule;

import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import {{root}}.{{feature}}.application.port.in.RefreshReportUseCase;
import {{root}}.core.util.exception.ErrorCodes;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.scheduler.Schedulers;

/**
 * Refreshes the report every {@code elioo.analytics.refresh-interval} (P52, R12). A plain {@code void} method on the
 * scheduler's thread: it subscribes to the use case on a bounded-elastic thread and waits for the result, so the next
 * run starts only after this one ends ({@code fixedDelay}). This class, a job of {@code adapter/in/schedule}, is with
 * the messaging listeners the one place a reactive service calls {@code block()}.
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
            refreshReportUseCase.refresh().subscribeOn(Schedulers.boundedElastic()).block();
        } catch (RuntimeException e) {
            log.warn("Report refresh failed, the next interval tries again: error={}", ErrorCodes.of(e));
        }
    }
}

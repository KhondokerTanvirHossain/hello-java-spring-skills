package com.elioo.audit.digest;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.scheduling.annotation.Scheduled;

import com.elioo.audit.chain.ChainVerifier;
import com.elioo.audit.chain.VerificationReport;
import com.elioo.audit.chain.VerificationReport.StreamResult;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * Verifies every chain against the database and the digests (GUIDE §17) at {@code elioo.audit.verify-cron}.
 * Scheduled in the service run only. Gauge {@code audit.chain.intact}: 1 after an intact run, 0 after a
 * broken one or one that failed (a database or digest destination it could not read: a chain not checked is
 * not known intact), -1 before the first; anything but 1 needs a look. A failed run also counts
 * {@code audit.verify.failures} and is logged by the failure's class only. A broken stream is logged as its
 * name, seq and problem: never a row's values.
 */
@Slf4j
public class VerifyJob {

    static final String INTACT = "audit.chain.intact";
    static final String FAILURES = "audit.verify.failures";

    private final ChainVerifier verifier;
    private final AtomicInteger intact = new AtomicInteger(-1);
    private final Counter failures;

    public VerifyJob(ChainVerifier verifier, MeterRegistry registry) {
        this.verifier = Objects.requireNonNull(verifier, "verifier");
        Gauge.builder(INTACT, intact, AtomicInteger::get)
                .description("1 when the last verification found every audit chain intact, 0 when not, -1 before the first")
                .strongReference(true)
                .register(registry);
        this.failures = Counter.builder(FAILURES)
                .description("Verifications that failed before they could check every chain")
                .register(registry);
    }

    @Scheduled(cron = "${elioo.audit.verify-cron}", zone = "Etc/UTC")
    void scheduled() {
        run();
    }

    /**
     * Verifies every stream and sets the gauge.
     *
     * @throws RuntimeException the verification failed; the gauge reads 0 and the failure is counted
     */
    public VerificationReport run() {
        VerificationReport report;
        try {
            report = verifier.verifyAll();
        } catch (RuntimeException e) {
            intact.set(0);
            failures.increment();
            // The class only: a driver's message can quote a row.
            log.error("Audit chain verification failed: {}", e.getClass().getName());
            throw e;
        }
        intact.set(report.intact() ? 1 : 0);
        if (report.intact()) {
            log.info("Audit chains intact: {} streams checked", report.streams().size());
        } else {
            for (StreamResult stream : report.streams()) {
                if (!stream.intact()) {
                    log.error("Audit chain broken: stream {} at seq {}: {}", stream.stream(), stream.firstBrokenSeq(),
                            stream.problem());
                }
            }
        }
        return report;
    }
}

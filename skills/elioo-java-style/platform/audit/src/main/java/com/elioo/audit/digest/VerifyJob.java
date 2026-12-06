package com.elioo.audit.digest;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.scheduling.annotation.Scheduled;

import com.elioo.audit.chain.ChainVerifier;
import com.elioo.audit.chain.VerificationReport;
import com.elioo.audit.chain.VerificationReport.StreamResult;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * Verifies every chain against the database and the digests (GUIDE §17) at {@code elioo.audit.verify-cron}.
 * Scheduled in the service run only. Gauge {@code audit.chain.intact}: 1 after an intact run, 0 after a
 * broken one, -1 before the first; anything but 1 after a run needs a look. A broken stream is logged as
 * its name, seq and problem: never a row's values.
 */
@Slf4j
public class VerifyJob {

    static final String INTACT = "audit.chain.intact";

    private final ChainVerifier verifier;
    private final AtomicInteger intact = new AtomicInteger(-1);

    public VerifyJob(ChainVerifier verifier, MeterRegistry registry) {
        this.verifier = Objects.requireNonNull(verifier, "verifier");
        Gauge.builder(INTACT, intact, AtomicInteger::get)
                .description("1 when the last verification found every audit chain intact, 0 when not, -1 before the first")
                .strongReference(true)
                .register(registry);
    }

    @Scheduled(cron = "${elioo.audit.verify-cron}", zone = "Etc/UTC")
    void scheduled() {
        run();
    }

    /** Verifies every stream and sets the gauge. */
    public VerificationReport run() {
        VerificationReport report = verifier.verifyAll();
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

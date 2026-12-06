package com.elioo.audit.digest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.audit.chain.ChainVerifier;
import com.elioo.audit.chain.VerificationReport;
import com.elioo.audit.chain.VerificationReport.Problem;
import com.elioo.audit.chain.VerificationReport.StreamResult;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/** The verification job's gauge: -1 before its first run, then 1 intact or 0 broken. */
@DisplayName("VerifyJob")
class VerifyJobTest {

    private static final Instant AT = Instant.parse("2026-12-06T03:00:00Z");

    @Test
    @DisplayName("audit.chain.intact reads -1 before the first run, 1 after an intact one, 0 after a broken one")
    void gaugeFollowsTheLastRun() {
        ChainVerifier verifier = mock(ChainVerifier.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        VerifyJob job = new VerifyJob(verifier, registry);
        when(verifier.verifyAll())
                .thenReturn(new VerificationReport(true, AT, List.of(new StreamResult("console", 3, null, null))))
                .thenReturn(new VerificationReport(false, AT,
                        List.of(new StreamResult("console", 3, 2L, Problem.HASH_MISMATCH))));

        assertThat(gauge(registry)).isEqualTo(-1.0);
        assertThat(job.run().intact()).isTrue();
        assertThat(gauge(registry)).isEqualTo(1.0);
        assertThat(job.run().intact()).isFalse();
        assertThat(gauge(registry)).isZero();
    }

    private static double gauge(SimpleMeterRegistry registry) {
        return registry.get("audit.chain.intact").gauge().value();
    }
}

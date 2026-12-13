package com.elioo.audit.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.audit.chain.VerificationReport;
import com.elioo.audit.chain.VerificationReport.Problem;
import com.elioo.audit.chain.VerificationReport.Removal;
import com.elioo.audit.chain.VerificationReport.StreamResult;

/** The verify run's report text: a stream removed with its tenant is named as removed, never as intact. */
@DisplayName("VerifyRun text")
class VerifyRunTest {

    private static final Instant AT = Instant.parse("2026-12-13T03:00:00Z");
    private static final Instant REMOVED_AT = Instant.parse("2026-12-12T10:15:30.123456Z");

    @Test
    @DisplayName("no problem and a removed stream: NO PROBLEM, 1 REMOVED, and the stream removed by its command")
    void removedStreamIsNamed() {
        UUID command = UUID.randomUUID();
        VerificationReport report = new VerificationReport(true, AT, List.of(new StreamResult("console", 3, null, null),
                new StreamResult("acme/appointment.audit.v1:0", 0, null, null, new Removal(command, REMOVED_AT))));

        assertThat(VerifyRun.text(report)).isEqualTo("""
                audit verification: NO PROBLEM, 1 REMOVED at 2026-12-13T03:00:00Z
                console: ok, 3 rows
                acme/appointment.audit.v1:0: removed by command %s at 2026-12-12T10:15:30.123456Z
                """.formatted(command));
    }

    @Test
    @DisplayName("nothing removed is INTACT; a broken stream is PROBLEM FOUND")
    void intactAndBroken() {
        assertThat(VerifyRun.text(new VerificationReport(true, AT, List.of(new StreamResult("console", 3, null, null)))))
                .startsWith("audit verification: INTACT at ");
        assertThat(VerifyRun.text(new VerificationReport(false, AT,
                List.of(new StreamResult("console", 3, 2L, Problem.HASH_MISMATCH)))))
                .isEqualTo("audit verification: PROBLEM FOUND at 2026-12-13T03:00:00Z\nconsole: BROKEN at seq 2, HASH_MISMATCH\n");
    }
}

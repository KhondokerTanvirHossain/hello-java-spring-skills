package com.elioo.appointment.core.util.exception;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** What may be said about a failure (GUIDE §7, §9): a code or class, a constraint's name. */
@DisplayName("ErrorCodes")
class ErrorCodesTest {

    @Test
    @DisplayName("constraintName reads the name from anywhere in the cause chain")
    void readsConstraintNameFromCause() {
        RuntimeException e = new RuntimeException("wrapped",
                new IllegalStateException("duplicate key value violates unique constraint \"patient_mobile_key\""));

        assertThat(ErrorCodes.constraintName(e)).isEqualTo("patient_mobile_key");
    }

    @Test
    @DisplayName("constraintName is unknown when no message names a constraint")
    void unknownWithoutConstraint() {
        assertThat(ErrorCodes.constraintName(new IllegalStateException("boom"))).isEqualTo("unknown");
    }

    @Test
    @DisplayName("constraintName terminates on a two-step cause cycle")
    void cyclicCauseTerminates() {
        IllegalStateException first = new IllegalStateException("first");
        IllegalArgumentException second = new IllegalArgumentException("second", first);
        first.initCause(second);

        String name = assertTimeoutPreemptively(Duration.ofSeconds(1), () -> ErrorCodes.constraintName(first));

        assertThat(name).isEqualTo("unknown");
    }
}

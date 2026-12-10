package com.elioo.tenants.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("StepErrors")
class StepErrorsTest {

    @Test
    @DisplayName("userinfo in a URL and what follows password=, secret= or token= are masked")
    void secretsAndUserinfoAreMasked() {
        String text = StepErrors.describe(new StepFailedException("cannot reach jdbc:postgresql://u:pw@h/db, retry with password=x"));

        assertThat(text).startsWith("StepFailedException: ");
        assertThat(text).contains("jdbc:postgresql://***@h/db").contains("password=***");
        assertThat(text).doesNotContain("u:pw").doesNotContain("=x");
        assertThat(StepErrors.describe(new StepFailedException("bad TOKEN=abc123 and more"))).isEqualTo("StepFailedException: bad TOKEN=***");
        assertThat(StepErrors.describe(new StepFailedException("secret=s3 token=t"))).isEqualTo("StepFailedException: secret=***");
    }

    @Test
    @DisplayName("a long message is cut to 500 characters and a missing one leaves the class name")
    void longMessagesCut() {
        assertThat(StepErrors.describe(new StepFailedException("x".repeat(2_000)))).hasSize(500);
        assertThat(StepErrors.describe(new IllegalArgumentException())).isEqualTo("IllegalArgumentException");
    }

    @Test
    @DisplayName("a foreign exception keeps its class name only (its message is not ours), an SQLException its SQLState")
    void foreignMessagesAreNotKept() {
        assertThat(StepErrors.describe(new IllegalStateException("cannot reach jdbc:postgresql://u:pw@h/db"))).isEqualTo("IllegalStateException");
        assertThat(StepErrors.describe(new java.sql.SQLException("password=hunter2", "28P01"))).isEqualTo("SQLException: SQLState 28P01");
    }
}

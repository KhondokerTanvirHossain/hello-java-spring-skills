package com.elioo.appointment.core.response;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.appointment.core.validation.ErrorCode;

/** The problem inside the error envelope (GUIDE §8, decided: D1). */
@DisplayName("ProblemDetail.of")
class ProblemDetailTest {

    private static final String BASE = "https://errors.example/";
    private static final Instant AT = Instant.parse("2026-12-01T08:00:00Z");

    @Test
    @DisplayName("takes status, title, type slug and code from the error code")
    void fromTheErrorCode() {
        ProblemDetail problem = ProblemDetail.of(ErrorCode.NOT_FOUND, "id=42", "/api/v1/x", BASE, AT);

        assertThat(problem.getStatus()).isEqualTo(404);
        assertThat(problem.getTitle()).isEqualTo("Not Found");
        assertThat(problem.getType()).isEqualTo(BASE + "not-found");
        assertThat(problem.getCode()).isEqualTo("NOT_FOUND");
        assertThat(problem.getDetail()).isEqualTo("id=42");
        assertThat(problem.getInstance()).isEqualTo("/api/v1/x");
        assertThat(problem.getTimestamp()).isEqualTo(AT);
    }

    @Test
    @DisplayName("without a detail, carries the code's fixed message")
    void defaultDetail() {
        ProblemDetail problem = ProblemDetail.of(ErrorCode.DOWNSTREAM_UNAVAILABLE, null, "/x", BASE, AT);

        assertThat(problem.getDetail()).isEqualTo("A dependent service is unavailable");
        assertThat(problem.getType()).isEqualTo(BASE + "service-unavailable");
    }
}

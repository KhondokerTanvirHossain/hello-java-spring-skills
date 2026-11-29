package com.elioo.appointment.core.adapter.in.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebInputException;

import com.elioo.appointment.core.response.ApiResponse;
import com.elioo.appointment.core.response.ProblemDetail;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

import reactor.test.StepVerifier;

/** The one exception handler (GUIDE §8): status, code and a body that never echoes input. */
@DisplayName("GlobalExceptionHandler")
class GlobalExceptionHandlerTest {

    private static final String BASE_URI = "https://api.eliooo.org/errors/";

    private static final Instant NOW = Instant.parse("2026-11-21T08:00:00Z");

    private final GlobalExceptionHandler handler =
            new GlobalExceptionHandler(Clock.fixed(NOW, ZoneOffset.UTC), BASE_URI);
    private final MockServerHttpRequest request = MockServerHttpRequest.get("/api/v1/things/1").build();

    private static ProblemDetail problemOf(ResponseEntity<ApiResponse<Void>> response) {
        assertThat(response.getBody()).isNotNull();
        return response.getBody().getError();
    }

    @Nested
    @DisplayName("application errors")
    class Application {

        @Test
        @DisplayName("an AppException answers its code's status and name")
        void appExceptionKeepsItsCode() {
            StepVerifier.create(handler.handleAppException(new AppException(ErrorCode.NOT_FOUND), request))
                    .assertNext(response -> {
                        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
                        ProblemDetail problem = problemOf(response);
                        assertThat(problem.getCode()).isEqualTo("NOT_FOUND");
                        assertThat(problem.getType()).isEqualTo(BASE_URI + "not-found");
                        assertThat(problem.getInstance()).isEqualTo("/api/v1/things/1");
                        assertThat(problem.getTimestamp()).isEqualTo(NOW);
                    })
                    .verifyComplete();
        }
    }

    @Nested
    @DisplayName("Spring's own errors")
    class Spring {

        @Test
        @DisplayName("an unreadable request is 400 REQUEST_INVALID")
        void unreadableInputIs400() {
            StepVerifier.create(handler.handleInput(new ServerWebInputException("bad"), request))
                    .assertNext(response -> {
                        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
                        assertThat(problemOf(response).getCode()).isEqualTo("REQUEST_INVALID");
                    })
                    .verifyComplete();
        }

        @Test
        @DisplayName("a status error keeps its status, as HTTP_<status>, with a timestamp")
        void statusErrorKeepsItsStatus() {
            StepVerifier.create(handler.handleStatus(new ResponseStatusException(HttpStatus.METHOD_NOT_ALLOWED), request))
                    .assertNext(response -> {
                        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);
                        assertThat(problemOf(response).getCode()).isEqualTo("HTTP_405");
                        assertThat(problemOf(response).getTimestamp()).isEqualTo(NOW);
                    })
                    .verifyComplete();
        }
    }

    @Nested
    @DisplayName("unexpected errors")
    class Unexpected {

        @Test
        @DisplayName("are 500 INTERNAL_ERROR, and the exception text never reaches the body")
        void unexpectedIs500WithoutItsText() {
            IllegalStateException ex = new IllegalStateException("Key (mobile)=(01700000001)");

            StepVerifier.create(handler.handleUnexpected(ex, request))
                    .assertNext(response -> {
                        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
                        ProblemDetail problem = problemOf(response);
                        assertThat(problem.getCode()).isEqualTo("INTERNAL_ERROR");
                        assertThat(problem.getDetail()).doesNotContain("01700000001");
                    })
                    .verifyComplete();
        }
    }
}

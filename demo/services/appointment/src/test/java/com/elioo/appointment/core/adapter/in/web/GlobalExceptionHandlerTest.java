package com.elioo.appointment.core.adapter.in.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.support.WebExchangeBindException;
import org.springframework.web.server.MethodNotAllowedException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebInputException;

import com.elioo.appointment.core.response.ApiResponse;
import com.elioo.appointment.core.response.ProblemDetail;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

import io.r2dbc.spi.R2dbcTimeoutException;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import tools.jackson.databind.json.JsonMapper;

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

        @Test
        @DisplayName("a code that says when to retry sends Retry-After with it; every other code sends none")
        void retryAfterComesFromTheCode() {
            assertThat(Arrays.stream(ErrorCode.values()).filter(code -> code.getRetryAfterSeconds() > 0))
                    .as("codes that carry a retry-after (none would pass for nothing)").isNotEmpty();
            for (ErrorCode code : ErrorCode.values()) {
                StepVerifier.create(handler.handleAppException(new AppException(code), request))
                        .assertNext(response -> assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER))
                                .as("Retry-After of %s", code)
                                .isEqualTo(code.getRetryAfterSeconds() > 0 ? String.valueOf(code.getRetryAfterSeconds()) : null))
                        .verifyComplete();
            }
        }

        @Test
        @DisplayName("an invalid body is 400 FIELD_INVALID naming the fields, never their values")
        void invalidBodyNamesTheFieldsOnly() throws Exception {
            BeanPropertyBindingResult result = new BeanPropertyBindingResult(new Object(), "body");
            result.addError(new FieldError("body", "mobile", "01700000001", false, null, null, "bad"));
            result.addError(new FieldError("body", "name", "Rahima Begum", false, null, null, "bad"));
            MethodParameter parameter = new MethodParameter(Object.class.getMethod("equals", Object.class), 0);

            StepVerifier.create(handler.handleBindException(new WebExchangeBindException(parameter, result), request))
                    .assertNext(response -> {
                        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
                        ProblemDetail problem = problemOf(response);
                        assertThat(problem.getCode()).isEqualTo("FIELD_INVALID");
                        assertThat(problem.getDetail()).isEqualTo("Invalid fields: mobile, name")
                                .doesNotContain("01700000001", "Rahima");
                    })
                    .verifyComplete();
        }
    }

    @Nested
    @DisplayName("the envelope's media type")
    class MediaTypes {

        /**
         * Every answer says it is JSON, whatever the request's {@code Accept}: without it, a client asking
         * for HTML would get 406 instead of the real status, and lose {@code Retry-After} and {@code Allow}.
         */
        @Test
        @DisplayName("every answer is application/json, whichever handler wrote it")
        void everyAnswerIsJson() {
            List<Mono<ResponseEntity<ApiResponse<Void>>>> answers = List.of(
                    handler.handleAppException(new AppException(ErrorCode.TENANT_NOT_READY), request),
                    handler.handleInput(new ServerWebInputException("bad"), request),
                    handler.handleStatus(new MethodNotAllowedException(HttpMethod.DELETE, Set.of(HttpMethod.GET)), request),
                    handler.handleDatabaseUnavailable(new CannotCreateTransactionException("no connection"), request),
                    handler.handleUnexpected(new IllegalStateException("boom"), request));
            for (Mono<ResponseEntity<ApiResponse<Void>>> answer : answers) {
                StepVerifier.create(answer)
                        .assertNext(response -> assertThat(response.getHeaders().getContentType())
                                .as("Content-Type of %s", response.getStatusCode()).isEqualTo(MediaType.APPLICATION_JSON))
                        .verifyComplete();
            }
        }

        @Test
        @DisplayName("a status error keeps Spring's own headers beside the JSON type: 405 keeps Allow")
        void statusErrorKeepsAllow() {
            StepVerifier.create(handler.handleStatus(
                            new MethodNotAllowedException(HttpMethod.DELETE, Set.of(HttpMethod.GET)), request))
                    .assertNext(response -> {
                        assertThat(response.getHeaders().getAllow()).containsExactly(HttpMethod.GET);
                        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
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

        @Test
        @DisplayName("a transaction that could not start is 500 DATABASE_ERROR")
        void transactionStartFailureIsDatabaseError() {
            CannotCreateTransactionException ex = new CannotCreateTransactionException(
                    "Could not open R2DBC Connection for transaction", new IllegalStateException("pool exhausted"));

            StepVerifier.create(handler.handleDatabaseUnavailable(ex, request))
                    .assertNext(response -> {
                        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
                        assertThat(problemOf(response).getCode()).isEqualTo("DATABASE_ERROR");
                        assertThat(problemOf(response).getDetail()).isEqualTo("Database operation failed");
                    })
                    .verifyComplete();
        }

        @Test
        @DisplayName("a pool acquire timeout is 500 DATABASE_ERROR with no driver text in the body")
        void poolAcquireTimeoutIsDatabaseError() {
            DataAccessResourceFailureException ex = new DataAccessResourceFailureException(
                    "Failed to obtain R2DBC Connection",
                    new R2dbcTimeoutException("Connection acquisition timed out after 1000ms"));

            StepVerifier.create(handler.handleDatabaseUnavailable(ex, request))
                    .assertNext(response -> {
                        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
                        assertThat(problemOf(response).getCode()).isEqualTo("DATABASE_ERROR");
                        String body = JsonMapper.builder().build().writeValueAsString(response.getBody());
                        assertThat(body).doesNotContain("R2dbcTimeout", "acquisition");
                    })
                    .verifyComplete();
        }
    }
}

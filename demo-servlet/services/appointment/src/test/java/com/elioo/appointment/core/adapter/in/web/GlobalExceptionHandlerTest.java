package com.elioo.appointment.core.adapter.in.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLTransientConnectionException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.mock.http.MockHttpInputMessage;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingPathVariableException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import com.elioo.appointment.core.response.ApiResponse;
import com.elioo.appointment.core.response.ProblemDetail;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

import tools.jackson.databind.json.JsonMapper;

/** The one exception handler (GUIDE §8): status, code and a body that never echoes input. */
@DisplayName("GlobalExceptionHandler")
class GlobalExceptionHandlerTest {

    private static final String BASE_URI = "https://api.eliooo.org/errors/";

    private static final Instant NOW = Instant.parse("2026-11-21T08:00:00Z");

    private final GlobalExceptionHandler handler =
            new GlobalExceptionHandler(Clock.fixed(NOW, ZoneOffset.UTC), BASE_URI);
    private final MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/things/1");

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
            ResponseEntity<ApiResponse<Void>> response = handler.handleAppException(new AppException(ErrorCode.NOT_FOUND), request);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
            ProblemDetail problem = problemOf(response);
            assertThat(problem.getCode()).isEqualTo("NOT_FOUND");
            assertThat(problem.getType()).isEqualTo(BASE_URI + "not-found");
            assertThat(problem.getInstance()).isEqualTo("/api/v1/things/1");
            assertThat(problem.getTimestamp()).isEqualTo(NOW);
        }
    }

    @Nested
    @DisplayName("Spring's own errors")
    class Spring {

        @Test
        @DisplayName("an unreadable request is 400 REQUEST_INVALID")
        void unreadableInputIs400() {
            ResponseEntity<ApiResponse<Void>> response = handler.handleInput(
                    new HttpMessageNotReadableException("bad", new MockHttpInputMessage(new byte[0])), request);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(problemOf(response).getCode()).isEqualTo("REQUEST_INVALID");
        }

        @Test
        @DisplayName("a missing path variable (the route and the method disagree) keeps its 500, as HTTP_500")
        void missingPathVariableIs500() throws Exception {
            MethodParameter parameter = new MethodParameter(Object.class.getMethod("equals", Object.class), 0);

            ResponseEntity<ApiResponse<Void>> response =
                    handler.handleInput(new MissingPathVariableException("id", parameter), request);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
            assertThat(problemOf(response).getCode()).isEqualTo("HTTP_500");
        }

        @Test
        @DisplayName("an invalid body is 400 FIELD_INVALID naming the fields, never their values")
        void invalidBodyNamesTheFieldsOnly() throws Exception {
            BeanPropertyBindingResult result = new BeanPropertyBindingResult(new Object(), "body");
            result.addError(new FieldError("body", "mobile", "01700000001", false, null, null, "bad"));
            MethodParameter parameter = new MethodParameter(Object.class.getMethod("equals", Object.class), 0);

            ResponseEntity<ApiResponse<Void>> response =
                    handler.handleBindException(new MethodArgumentNotValidException(parameter, result), request);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            ProblemDetail problem = problemOf(response);
            assertThat(problem.getCode()).isEqualTo("FIELD_INVALID");
            assertThat(problem.getDetail()).contains("mobile").doesNotContain("01700000001");
        }

        @Test
        @DisplayName("a status error keeps its status, as HTTP_<status>, with a timestamp")
        void statusErrorKeepsItsStatus() {
            ResponseEntity<ApiResponse<Void>> response = handler.handleStatus(
                    new HttpRequestMethodNotSupportedException("DELETE", List.of("GET", "POST")), request);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);
            assertThat(response.getHeaders().getFirst(HttpHeaders.ALLOW)).contains("GET");
            assertThat(problemOf(response).getCode()).isEqualTo("HTTP_405");
            assertThat(problemOf(response).getTimestamp()).isEqualTo(NOW);
        }

        @Test
        @DisplayName("any other Spring 4xx error keeps its status too, never turned into a 500")
        void otherClientErrorsKeepTheirStatus() {
            ResponseEntity<ApiResponse<Void>> response =
                    handler.handleUnexpected(new MaxUploadSizeExceededException(1024), request);

            assertThat(response.getStatusCode().value()).isEqualTo(413);
            assertThat(problemOf(response).getCode()).isEqualTo("HTTP_413");
        }
    }

    @Nested
    @DisplayName("unexpected errors")
    class Unexpected {

        @Test
        @DisplayName("are 500 INTERNAL_ERROR, and the exception text never reaches the body")
        void unexpectedIs500WithoutItsText() {
            IllegalStateException ex = new IllegalStateException("Key (mobile)=(01700000001)");

            ResponseEntity<ApiResponse<Void>> response = handler.handleUnexpected(ex, request);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
            ProblemDetail problem = problemOf(response);
            assertThat(problem.getCode()).isEqualTo("INTERNAL_ERROR");
            assertThat(problem.getDetail()).doesNotContain("01700000001");
        }

        /**
         * The database pool gave no connection in time (GUIDE §9 pool rule) and no adapter wrapped
         * it: 500 INTERNAL_ERROR, the reactive stack's answer for its pool's equivalent failure. In
         * a slice the adapter wraps it first, as DATABASE_ERROR, on both stacks.
         */
        @Test
        @DisplayName("a pool timeout no adapter wrapped is 500 INTERNAL_ERROR, as on the reactive stack, with no stack trace in the body")
        void poolTimeoutIs500WithoutItsTrace() {
            CannotGetJdbcConnectionException ex = new CannotGetJdbcConnectionException("Failed to obtain JDBC Connection",
                    new SQLTransientConnectionException("HikariPool-1 - Connection is not available, request timed out after 1000ms"));

            ResponseEntity<ApiResponse<Void>> response = handler.handleUnexpected(ex, request);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
            assertThat(problemOf(response).getCode()).isEqualTo("INTERNAL_ERROR");
            assertThat(problemOf(response).getDetail()).as("the code's own text").isEqualTo("Unexpected error");
            String body = JsonMapper.builder().build().writeValueAsString(response.getBody());
            assertThat(body).contains("\"code\":\"INTERNAL_ERROR\"")
                    .doesNotContain("CannotGetJdbcConnection", "Failed to obtain", "HikariPool", "SQLTransient", "\tat ", "at org.");
        }
    }
}

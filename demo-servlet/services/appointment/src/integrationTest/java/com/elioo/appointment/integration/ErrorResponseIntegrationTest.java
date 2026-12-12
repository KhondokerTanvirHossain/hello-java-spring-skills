package com.elioo.appointment.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.client.EntityExchangeResult;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.elioo.appointment.core.filters.HeaderNames;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;
import com.elioo.appointment.integration.security.TestJwts;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Spring's own errors keep their status and arrive in the envelope (GUIDE §8, decided: D1), and so
 * does an error raised in a filter, outside every handler. Runs on the kit alone: test-only routes
 * and a test-only failing filter. An authenticated caller: without a token, security answers 401
 * before routing.
 */
@DisplayName("Error responses")
@ExtendWith(OutputCaptureExtension.class)
@Import({ErrorResponseIntegrationTest.Routes.class, ErrorResponseIntegrationTest.FailingFilter.class})
class ErrorResponseIntegrationTest extends AbstractIntegrationTest {

    private static final String BASE = "/api/v1/test/kit-a";
    private static final JsonMapper JSON = new JsonMapper();

    /** A body with one constrained field. */
    record Thing(@Size(max = 3) String name) {
    }

    /**
     * Test-only routes: one that takes a JSON body, one that throws an AppException, two with a
     * constrained parameter, and one whose path variable is missing from its route.
     */
    @RestController
    static class Routes {

        @PostMapping(path = BASE + "/things", consumes = MediaType.APPLICATION_JSON_VALUE)
        String create(@Valid @RequestBody Thing thing) {
            return "created";
        }

        @GetMapping(BASE + "/missing-thing")
        String missing() {
            throw new AppException(ErrorCode.NOT_FOUND, "thingId=42");
        }

        @GetMapping(BASE + "/counted")
        String counted(@RequestParam @Min(1) int count) {
            return "counted";
        }

        @GetMapping(BASE + "/named")
        String named(@RequestParam("n") @Min(1) int count) {
            return "named";
        }

        @GetMapping(BASE + "/broken-route")
        String brokenRoute(@PathVariable String id) {
            return id;
        }
    }

    /** A filter that fails for one path: an error raised outside every handler. */
    @TestConfiguration
    static class FailingFilter {

        @Bean
        Filter failsOnPurpose() {
            return (request, response, chain) -> {
                switch (((HttpServletRequest) request).getRequestURI()) {
                    case BASE + "/filter-boom" -> throw new IllegalStateException("filter-boom-detail");
                    case BASE + "/filter-too-large" -> throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE);
                    case BASE + "/filter-odd-status" -> throw new ResponseStatusException(HttpStatusCode.valueOf(499));
                    case BASE + "/filter-db-down" -> throw new AppException(ErrorCode.DATABASE_ERROR);
                    default -> chain.doFilter(request, response);
                }
            };
        }
    }

    private static String bearer() {
        return "Bearer " + TestJwts.token("user-a", "KIT-A");
    }

    /**
     * Sends the request, expects the status in the envelope as JSON, and checks the body holds no
     * exception name and no stack frame.
     */
    private static JsonNode envelope(RestTestClient.RequestHeadersSpec<?> request, int status) {
        String body = request.exchange()
                .expectStatus().isEqualTo(status)
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();
        assertThat(body).as("error body").isNotNull()
                .doesNotContain("Exception")
                .doesNotContain("at com.")
                .doesNotContain("at org.");
        JsonNode json = JSON.readTree(body);
        assertThat(json.path("success").asBoolean(true)).isFalse();
        assertThat(json.path("status").asInt()).isEqualTo(status);
        assertThat(json.path("error").path("status").asInt()).isEqualTo(status);
        return json.path("error");
    }

    /** The captured JSON log lines, each as its JSON text. */
    private static List<String> logLines(CapturedOutput output) {
        return LogLines.json(output).stream().map(JsonNode::toString).toList();
    }

    @Test
    @DisplayName("an unknown route is 404 in the envelope, with an Instant timestamp")
    void unknownRouteIs404InTheEnvelope() {
        JsonNode error = envelope(restTestClient.get().uri(BASE + "/nope")
                .header("Authorization", bearer()), 404);

        assertThat(error.path("code").asString()).isEqualTo("HTTP_404");
        assertThat(error.path("instance").asString()).isEqualTo(BASE + "/nope");
        assertThat(error.path("timestamp").asString()).matches(".*Z$");
    }

    @Test
    @DisplayName("an unknown route asked for as HTML is still 404 in the JSON envelope, never a forward to /error")
    void unknownRouteAskedAsHtmlIs404() {
        JsonNode error = envelope(restTestClient.get().uri(BASE + "/nope")
                .header("Authorization", bearer())
                .accept(MediaType.TEXT_HTML), 404);

        assertThat(error.path("code").asString()).isEqualTo("HTTP_404");
    }

    @Test
    @DisplayName("a wrong method asked for as HTML is still 405 in the JSON envelope")
    void wrongMethodAskedAsHtmlIs405() {
        JsonNode error = envelope(restTestClient.delete().uri(BASE + "/things")
                .header("Authorization", bearer())
                .accept(MediaType.TEXT_HTML), 405);

        assertThat(error.path("code").asString()).isEqualTo("HTTP_405");
    }

    @Test
    @DisplayName("a method the route does not take is 405 in the envelope")
    void wrongMethodIs405() {
        JsonNode error = envelope(restTestClient.delete().uri(BASE + "/things")
                .header("Authorization", bearer()), 405);

        assertThat(error.path("code").asString()).isEqualTo("HTTP_405");
    }

    @Test
    @DisplayName("a media type the route does not take is 415 in the envelope")
    void unsupportedMediaTypeIs415() {
        JsonNode error = envelope(restTestClient.post().uri(BASE + "/things")
                .header("Authorization", bearer())
                .contentType(MediaType.TEXT_PLAIN)
                .body("name=abc"), 415);

        assertThat(error.path("code").asString()).isEqualTo("HTTP_415");
    }

    @Test
    @DisplayName("malformed JSON is 400 REQUEST_INVALID in the envelope")
    void malformedJsonIs400() {
        JsonNode error = envelope(restTestClient.post().uri(BASE + "/things")
                .header("Authorization", bearer())
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"name\":"), 400);

        assertThat(error.path("code").asString()).isEqualTo("REQUEST_INVALID");
    }

    @Test
    @DisplayName("an invalid field is 400 FIELD_INVALID naming the field, never its value")
    void invalidFieldIs400WithTheField() {
        JsonNode error = envelope(restTestClient.post().uri(BASE + "/things")
                .header("Authorization", bearer())
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"name\":\"01700000001\"}"), 400);

        assertThat(error.path("code").asString()).isEqualTo("FIELD_INVALID");
        assertThat(error.path("detail").asString()).contains("name").doesNotContain("01700000001");
    }

    @Test
    @DisplayName("a constrained handler parameter out of range is 400 FIELD_INVALID naming the parameter, never its value")
    void constrainedParameterIsFieldInvalid() {
        JsonNode error = envelope(restTestClient.get().uri(BASE + "/counted?count=-7")
                .header("Authorization", bearer()), 400);

        assertThat(error.path("code").asString()).isEqualTo("FIELD_INVALID");
        assertThat(error.path("detail").asString()).isEqualTo("Invalid fields: count");
        assertThat(error.toString()).doesNotContain("-7");
    }

    @Test
    @DisplayName("a constrained handler parameter is named as the client sent it: its request name")
    void constrainedParameterUsesItsRequestName() {
        JsonNode error = envelope(restTestClient.get().uri(BASE + "/named?n=0")
                .header("Authorization", bearer()), 400);

        assertThat(error.path("code").asString()).isEqualTo("FIELD_INVALID");
        assertThat(error.path("detail").asString()).isEqualTo("Invalid fields: n");
    }

    @Test
    @DisplayName("a path variable missing from its route is 500 HTTP_500, as on the reactive stack")
    void missingPathVariableIs500() {
        JsonNode error = envelope(restTestClient.get().uri(BASE + "/broken-route")
                .header("Authorization", bearer()), 500);

        assertThat(error.path("code").asString()).isEqualTo("HTTP_500");
    }

    @Test
    @DisplayName("an AppException answers its code's status and name in the envelope")
    void appExceptionKeepsItsCode() {
        JsonNode error = envelope(restTestClient.get().uri(BASE + "/missing-thing")
                .header("Authorization", bearer()), 404);

        assertThat(error.path("code").asString()).isEqualTo("NOT_FOUND");
        assertThat(error.path("detail").asString()).isEqualTo("thingId=42");
    }

    @Test
    @DisplayName("nothing the client sent is echoed back in the error body")
    void nothingInTheBodyEchoesTheRequest() {
        String body = restTestClient.get().uri(BASE + "/nope?mobile=01700000001")
                .header("Authorization", bearer())
                .exchange()
                .expectStatus().isNotFound()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();

        assertThat(body).doesNotContain("01700000001");
    }

    @Test
    @DisplayName("an error raised in a filter is 500 INTERNAL_ERROR in the envelope; its query stays out of the logs, its message is kept")
    void filterErrorIsEnvelopedAndKeepsItsMessage(CapturedOutput output) {
        String traceId = TestTraceparents.newTraceId();
        JsonNode error = envelope(restTestClient.get().uri(BASE + "/filter-boom?mobile=01799999999")
                .header("Authorization", bearer())
                .header(HeaderNames.TRACEPARENT, TestTraceparents.header(traceId, true)), 500);

        assertThat(error.path("code").asString()).isEqualTo("INTERNAL_ERROR");
        List<String> lines = logLines(output);
        assertThat(lines).as("log lines of this request").anyMatch(line -> line.contains(traceId));
        // The code's own lines (the "message" field) carry the path, never the query. The stack
        // trace keeps the exception's message (D17 amended 2026-11-24).
        List<String> messages = lines.stream().map(line -> JSON.readTree(line).path("message").asString()).toList();
        assertThat(messages).as("our own log lines").anyMatch(message -> message.contains(BASE + "/filter-boom"));
        assertThat(messages).noneMatch(message -> message.contains("01799999999"));
        assertThat(lines).as("the stack trace keeps its message (D17 amended 2026-11-24)")
                .anyMatch(line -> line.contains(traceId) && line.contains("java.lang.IllegalStateException: filter-boom-detail"));
    }

    @Test
    @DisplayName("a status error raised in a filter keeps its status, as HTTP_<status>, in the envelope")
    void filterStatusErrorKeepsItsStatus() {
        JsonNode error = envelope(restTestClient.get().uri(BASE + "/filter-too-large")
                .header("Authorization", bearer()), 413);

        assertThat(error.path("code").asString()).isEqualTo("HTTP_413");
    }

    @Test
    @DisplayName("a status error raised in a filter with a status HttpStatus does not name keeps it, as HTTP_<status>")
    void filterStatusErrorWithAnUnnamedStatusKeepsIt() {
        JsonNode error = envelope(restTestClient.get().uri(BASE + "/filter-odd-status")
                .header("Authorization", bearer()), 499);

        assertThat(error.path("code").asString()).isEqualTo("HTTP_499");
        assertThat(error.path("title").asString()).isEqualTo("HTTP 499");
    }

    @Test
    @DisplayName("a 5xx AppException raised in a filter is logged at ERROR with the request's trace id, without a stack trace")
    void filterServerErrorIsLoggedAtError(CapturedOutput output) {
        String traceId = TestTraceparents.newTraceId();
        JsonNode error = envelope(restTestClient.get().uri(BASE + "/filter-db-down")
                .header("Authorization", bearer())
                .header(HeaderNames.TRACEPARENT, TestTraceparents.header(traceId, true)), 500);

        assertThat(error.path("code").asString()).isEqualTo("DATABASE_ERROR");
        // Filtered by this request's trace id: the captured output spans the class's earlier tests.
        assertThat(logLines(output)).filteredOn(line -> line.contains(BASE + "/filter-db-down") && line.contains("DATABASE_ERROR")
                        && line.contains(traceId))
                .as("the handler's line for this request")
                .singleElement()
                .satisfies(line -> assertThat(line).contains("\"level\":\"ERROR\"")
                        .contains("\"Trace-Id\":\"" + traceId + "\"")
                        .doesNotContain("stack_trace"));
    }

    @Test
    @DisplayName("the envelope's meta.requestId is the Trace-Id response header: refused, routed and filter errors alike (P42)")
    void requestIdIsTheTraceIdHeader() {
        for (String path : List.of(BASE + "/nope", BASE + "/filter-boom")) {
            for (boolean withToken : List.of(true, false)) {
                EntityExchangeResult<String> result = restTestClient.get().uri(path)
                        .headers(headers -> {
                            if (withToken) {
                                headers.setBearerAuth(TestJwts.token("user-a", "KIT-A"));
                            }
                        })
                        .exchange()
                        .expectBody(String.class)
                        .returnResult();

                String traceId = result.getResponseHeaders().getFirst(HeaderNames.TRACE_ID);
                assertThat(traceId).as("Trace-Id of %s (token: %s)", path, withToken).matches("[0-9a-f]{32}");
                assertThat(JSON.readTree(result.getResponseBody()).path("meta").path("requestId").asString())
                        .as("meta.requestId of %s (token: %s)", path, withToken).isEqualTo(traceId);
            }
        }
    }
}

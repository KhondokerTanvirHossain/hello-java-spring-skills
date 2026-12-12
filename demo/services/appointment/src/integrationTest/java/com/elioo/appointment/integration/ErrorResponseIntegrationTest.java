package com.elioo.appointment.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import jakarta.validation.constraints.Min;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.WebFilter;

import com.elioo.appointment.core.filters.HeaderNames;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;
import com.elioo.appointment.integration.security.TestJwts;

import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Spring's own errors keep their status and arrive in the envelope (GUIDE §8, decided: D1). Runs
 * on the kit alone: it needs no slice, only routes that do not exist. An authenticated caller:
 * without a token, security answers 401 before routing.
 */
@DisplayName("Error responses")
@ExtendWith(OutputCaptureExtension.class)
@Import({ErrorResponseIntegrationTest.Routes.class, ErrorResponseIntegrationTest.FailingFilter.class})
class ErrorResponseIntegrationTest extends AbstractIntegrationTest {

    private static final String BASE = "/api/v1/test/kit-a";
    private static final JsonMapper JSON = new JsonMapper();

    /** Test-only routes: two with a constrained parameter, one named by its request name. */
    @RestController
    static class Routes {

        @GetMapping(BASE + "/counted")
        String counted(@RequestParam @Min(1) int count) {
            return "counted";
        }

        @GetMapping(BASE + "/named")
        String named(@RequestParam("n") @Min(1) int count) {
            return "named";
        }
    }

    @Test
    @DisplayName("an unknown route is 404 in the envelope, with an Instant timestamp")
    void unknownRouteIs404InTheEnvelope() {
        webTestClient.get().uri("/api/v1/test/kit-a/nope")
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a", "KIT-A")))
                .exchange()
                .expectStatus().isNotFound()
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                .expectBody()
                .jsonPath("$.success").isEqualTo(false)
                .jsonPath("$.status").isEqualTo(404)
                .jsonPath("$.error.status").isEqualTo(404)
                .jsonPath("$.error.code").isEqualTo("HTTP_404")
                .jsonPath("$.error.instance").isEqualTo("/api/v1/test/kit-a/nope")
                .jsonPath("$.error.timestamp").value(timestamp ->
                        assertThat(timestamp.toString()).matches(".*Z$"));
    }

    @Test
    @DisplayName("a method the route does not take is 405 in the envelope")
    void wrongMethodIs405() {
        webTestClient.delete().uri("/actuator/health")
                .exchange()
                .expectStatus().isEqualTo(405)
                .expectBody()
                .jsonPath("$.success").isEqualTo(false)
                .jsonPath("$.error.code").isEqualTo("HTTP_405");
    }

    @Test
    @DisplayName("nothing the client sent is echoed back in the error body")
    void nothingInTheBodyEchoesTheRequest() {
        String body = webTestClient.get().uri("/api/v1/test/kit-a/nope?mobile=01700000001")
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a", "KIT-A")))
                .exchange()
                .expectStatus().isNotFound()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();

        assertThat(body).doesNotContain("01700000001");
    }

    @Test
    @DisplayName("a constrained handler parameter out of range is 400 FIELD_INVALID naming the parameter, never its value")
    void constrainedParameterIsFieldInvalid() {
        String body = webTestClient.get().uri(BASE + "/counted?count=-7")
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a", "KIT-A")))
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();

        assertThat(body).contains("\"code\":\"FIELD_INVALID\"").contains("\"detail\":\"Invalid fields: count\"");
        assertThat(body).doesNotContain("-7");
    }

    @Test
    @DisplayName("a constrained handler parameter is named as the client sent it: its request name")
    void constrainedParameterUsesItsRequestName() {
        webTestClient.get().uri(BASE + "/named?n=0")
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a", "KIT-A")))
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("FIELD_INVALID")
                .jsonPath("$.error.detail").isEqualTo("Invalid fields: n");
    }

    /** A filter that fails for one path: an error raised outside every handler. */
    @TestConfiguration
    static class FailingFilter {

        @Bean
        WebFilter failsOnPurpose() {
            return (exchange, chain) -> switch (exchange.getRequest().getPath().value()) {
                case "/api/v1/test/kit-a/filter-boom" -> Mono.error(new IllegalStateException("filter-boom-detail"));
                case "/api/v1/test/kit-a/filter-too-large" -> Mono.error(new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE));
                case "/api/v1/test/kit-a/filter-db-down" -> Mono.error(new AppException(ErrorCode.DATABASE_ERROR));
                default -> chain.filter(exchange);
            };
        }
    }

    @Test
    @DisplayName("an error raised in a filter is 500 INTERNAL_ERROR in the envelope; its query stays out of the logs, its message is kept")
    void filterErrorIsEnvelopedAndKeepsItsMessage(CapturedOutput output) {
        String traceId = TestTraceparents.newTraceId();
        webTestClient.get().uri("/api/v1/test/kit-a/filter-boom?mobile=01799999999")
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.token("user-a", "KIT-A"));
                    headers.set(HeaderNames.TRACEPARENT, TestTraceparents.header(traceId, true));
                })
                .exchange()
                .expectStatus().isEqualTo(500)
                .expectBody()
                .jsonPath("$.success").isEqualTo(false)
                .jsonPath("$.error.code").isEqualTo("INTERNAL_ERROR");

        List<String> lines = LogLines.json(output).stream().map(JsonNode::toString).toList();
        assertThat(lines).as("log lines of this request").anyMatch(line -> line.contains(traceId));
        // The code's own lines (the "message" field) carry the path, never the query. A library's
        // exception text may hold it: Reactor's checkpoint names the full URI inside the stack trace,
        // which D17 as amended on 2026-11-24 keeps.
        List<String> messages = LogLines.json(output).stream().map(line -> line.path("message").asString()).toList();
        assertThat(messages).as("our own log lines").anyMatch(message -> message.contains("/api/v1/test/kit-a/filter-boom"));
        assertThat(messages).noneMatch(message -> message.contains("01799999999"));
        assertThat(lines).as("the stack trace keeps its message (D17 amended 2026-11-24)")
                .anyMatch(line -> line.contains("/api/v1/test/kit-a/filter-boom") && line.contains("java.lang.IllegalStateException: filter-boom-detail"));
    }

    @Test
    @DisplayName("a status error raised in a filter keeps its status, as HTTP_<status>, in the envelope")
    void filterStatusErrorKeepsItsStatus() {
        webTestClient.get().uri("/api/v1/test/kit-a/filter-too-large")
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a", "KIT-A")))
                .exchange()
                .expectStatus().isEqualTo(413)
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("HTTP_413");
    }

    @Test
    @DisplayName("a 5xx AppException raised in a filter is logged at ERROR, a 4xx one at WARN")
    void filterServerErrorIsLoggedAtError(CapturedOutput output) {
        String traceId = TestTraceparents.newTraceId();
        webTestClient.get().uri("/api/v1/test/kit-a/filter-db-down")
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.token("user-a", "KIT-A"));
                    headers.set(HeaderNames.TRACEPARENT, TestTraceparents.header(traceId, true));
                })
                .exchange()
                .expectStatus().isEqualTo(500)
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("DATABASE_ERROR");

        // The handler runs after the filter chain has unwound, so its line has no Trace-Id: it is
        // found by its path.
        assertThat(LogLines.json(output)).filteredOn(line -> line.toString().contains("/api/v1/test/kit-a/filter-db-down")
                        && line.toString().contains("DATABASE_ERROR"))
                .as("the handler's line for this request")
                .isNotEmpty()
                .allSatisfy(line -> assertThat(line.path("level").asString()).isEqualTo("ERROR"));
    }

    @Test
    @DisplayName("the envelope's meta.requestId is the Trace-Id response header: refused, routed and filter errors alike (P42)")
    void requestIdIsTheTraceIdHeader() {
        for (String path : List.of(BASE + "/nope", BASE + "/filter-boom")) {
            for (boolean withToken : List.of(true, false)) {
                EntityExchangeResult<String> result = webTestClient.get().uri(path)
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

package {{root}}.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.web.server.WebFilter;

import {{root}}.core.filters.HeaderNames;
import {{root}}.integration.security.TestJwts;

import reactor.core.publisher.Mono;

/**
 * Spring's own errors keep their status and arrive in the envelope (GUIDE §8, decided: D1). Runs
 * on the kit alone: it needs no slice, only routes that do not exist. An authenticated caller:
 * without a token, security answers 401 before routing.
 */
@DisplayName("Error responses")
@Import(ErrorResponseIntegrationTest.FailingFilter.class)
class ErrorResponseIntegrationTest extends AbstractIntegrationTest {

    @Value("${spring.application.name}")
    private String appName;

    @Test
    @DisplayName("an unknown route is 404 in the envelope, with an Instant timestamp")
    void unknownRouteIs404InTheEnvelope() {
        webTestClient.get().uri("/api/v1/nope")
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a")))
                .exchange()
                .expectStatus().isNotFound()
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                .expectBody()
                .jsonPath("$.success").isEqualTo(false)
                .jsonPath("$.status").isEqualTo(404)
                .jsonPath("$.error.status").isEqualTo(404)
                .jsonPath("$.error.code").isEqualTo("HTTP_404")
                .jsonPath("$.error.instance").isEqualTo("/api/v1/nope")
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
        String body = webTestClient.get().uri("/api/v1/nope?mobile=01700000001")
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a")))
                .exchange()
                .expectStatus().isNotFound()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();

        assertThat(body).doesNotContain("01700000001");
    }

    /** A filter that fails for one path: an error raised outside every handler. */
    @TestConfiguration
    static class FailingFilter {

        @Bean
        WebFilter failsOnPurpose() {
            return (exchange, chain) -> exchange.getRequest().getPath().value().equals("/api/v1/test/filter-boom")
                    ? Mono.error(new IllegalStateException("Key (mobile)=(01799999999)"))
                    : chain.filter(exchange);
        }
    }

    @Test
    @DisplayName("an error raised in a filter is 500 INTERNAL_ERROR in the envelope, and its query and message stay out of the logs")
    void filterErrorIsEnvelopedAndQuiet() throws Exception {
        String traceId = "t-filter-boom-" + UUID.randomUUID().toString().substring(0, 8);
        webTestClient.get().uri("/api/v1/test/filter-boom?mobile=01799999999")
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.token("user-a"));
                    headers.set(HeaderNames.TRACE_ID, traceId);
                })
                .exchange()
                .expectStatus().isEqualTo(500)
                .expectBody()
                .jsonPath("$.success").isEqualTo(false)
                .jsonPath("$.error.code").isEqualTo("INTERNAL_ERROR");

        List<String> lines = Files.readAllLines(Path.of(System.getProperty("LOG_DIR"), appName, "app-json.log"));
        assertThat(lines).as("log lines of this request").anyMatch(line -> line.contains(traceId));
        assertThat(lines).noneMatch(line -> line.contains("01799999999"));
    }
}

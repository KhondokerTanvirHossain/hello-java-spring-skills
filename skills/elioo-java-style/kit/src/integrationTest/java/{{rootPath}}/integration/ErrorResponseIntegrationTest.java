package {{root}}.integration;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import {{root}}.integration.security.TestJwts;

/**
 * Spring's own errors keep their status and arrive in the envelope (GUIDE §8, decided: D1). Runs
 * on the kit alone: it needs no slice, only routes that do not exist. An authenticated caller:
 * without a token, security answers 401 before routing.
 */
@DisplayName("Error responses")
class ErrorResponseIntegrationTest extends AbstractIntegrationTest {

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
}

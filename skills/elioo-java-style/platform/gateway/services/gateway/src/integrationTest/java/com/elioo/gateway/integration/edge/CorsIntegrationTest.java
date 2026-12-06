package com.elioo.gateway.integration.edge;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.test.context.TestPropertySource;

import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;

/** CORS with an allowlist: one origin, no credentials, the envelope on a refusal. */
@Import(CorsIntegrationTest.OpenSecurity.class)
@TestPropertySource(properties = "elioo.gateway.cors.allowed-origins=https://app.it.example")
class CorsIntegrationTest extends AbstractGatewayIntegrationTest {

    private static final String PATH = "/api/v2/appointment/patient/x";

    @LocalServerPort
    private int port;

    @BeforeEach
    void reset() {
        resetServers();
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    @Test
    void allowedOriginPreflight() {
        client.options().uri(uri(PATH)).header("Origin", "https://app.it.example")
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "Authorization, Idempotency-Key, trace-id")
                .exchange().expectStatus().isOk()
                .expectHeader().valueEquals("Access-Control-Allow-Origin", "https://app.it.example")
                .expectHeader().valueEquals("Access-Control-Max-Age", "600")
                .expectHeader().value("Access-Control-Allow-Methods", v -> assertThat(v)
                        .contains("GET", "POST", "PUT", "PATCH", "DELETE"))
                .expectHeader().doesNotExist("Access-Control-Allow-Credentials");
        assertThat(appointment.findAll(anyRequestedFor(anyUrl()))).isEmpty();
    }

    @Test
    void allowedOriginActualRequestExposesHeaders() {
        client.get().uri(uri(PATH)).header("Origin", "https://app.it.example").exchange().expectStatus().isOk()
                .expectHeader().valueEquals("Access-Control-Allow-Origin", "https://app.it.example")
                .expectHeader().value("Access-Control-Expose-Headers", v -> assertThat(v)
                        .contains("Trace-Id", "Retry-After"));
    }

    @Test
    void unknownOriginIs403Envelope() {
        client.get().uri(uri(PATH)).header("Origin", "https://evil.example").exchange()
                .expectStatus().isForbidden()
                .expectHeader().exists("Trace-Id")
                .expectHeader().doesNotExist("Access-Control-Allow-Origin")
                .expectBody().jsonPath("$.error.code").isEqualTo("AUTH_FORBIDDEN")
                .jsonPath("$.meta.requestId").value(id -> assertThat(id).isNotNull());
        assertThat(appointment.findAll(anyRequestedFor(anyUrl()))).isEmpty();
    }

    @Test
    void unknownOriginPreflightIs403Envelope() {
        client.options().uri(uri(PATH)).header("Origin", "https://evil.example")
                .header("Access-Control-Request-Method", "GET").exchange()
                .expectStatus().isForbidden()
                .expectBody().jsonPath("$.error.code").isEqualTo("AUTH_FORBIDDEN");
    }

    @Test
    void neverAllowsCredentials() {
        client.get().uri(uri(PATH)).header("Origin", "https://app.it.example").header("Cookie", "SESSION=x")
                .exchange().expectStatus().isOk()
                .expectHeader().doesNotExist("Access-Control-Allow-Credentials");
    }

    @Test
    void onlyApiPathsAreCorsEnabled() {
        client.get().uri(uri("/other")).header("Origin", "https://evil.example").exchange()
                .expectHeader().doesNotExist("Access-Control-Allow-Origin")
                .expectBody().jsonPath("$.error.code").isEqualTo("HTTP_404");
    }

    @TestConfiguration
    static class OpenSecurity {
        @Bean
        SecurityWebFilterChain open(ServerHttpSecurity http) {
            return http.csrf(ServerHttpSecurity.CsrfSpec::disable)
                    .headers(ServerHttpSecurity.HeaderSpec::disable)
                    .authorizeExchange(e -> e.anyExchange().permitAll()).build();
        }
    }
}

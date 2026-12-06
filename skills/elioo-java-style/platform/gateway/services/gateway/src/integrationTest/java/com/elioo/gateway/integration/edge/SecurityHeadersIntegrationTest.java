package com.elioo.gateway.integration.edge;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;

import java.net.URI;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;

import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;

/** The headers the gateway writes on its responses, per host and per kind of route. */
class SecurityHeadersIntegrationTest extends AbstractGatewayIntegrationTest {

    private static final String AUTH_HOST = "auth.it.example";
    private static final String TOKEN_PATH = "/api/v2/appointment/patient/x";
    private static final String PUBLIC_PATH = "/api/v2/appointment/public/x";

    @LocalServerPort
    private int port;

    @BeforeEach
    void reset() {
        resetServers();
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200)
                .withHeader("Cache-Control", "max-age=60").withBody("ok")));
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    @Test
    void apiResponseCarriesSecurityHeaders() {
        client.get().uri(uri(TOKEN_PATH)).header(HttpHeaders.AUTHORIZATION, "Bearer " + activeToken("u1")).exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
                .expectHeader().valueEquals("Referrer-Policy", "no-referrer")
                .expectHeader().valueEquals("Strict-Transport-Security", "max-age=31536000")
                .expectHeader().valueEquals("X-Frame-Options", "DENY")
                .expectHeader().valueEquals("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'")
                .expectHeader().exists("Trace-Id");
    }

    @Test
    void tokenRouteIsNoStore() {
        client.get().uri(uri(TOKEN_PATH)).header(HttpHeaders.AUTHORIZATION, "Bearer " + activeToken("u1")).exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("Cache-Control", "no-store");
    }

    @Test
    void tokenRouteRefusalIsNoStoreWithSecurityHeaders() {
        client.get().uri(uri(TOKEN_PATH)).exchange().expectStatus().isUnauthorized()
                .expectHeader().valueEquals("Cache-Control", "no-store")
                .expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
                .expectHeader().valueEquals("Referrer-Policy", "no-referrer")
                .expectHeader().valueEquals("Strict-Transport-Security", "max-age=31536000")
                .expectHeader().valueEquals("X-Frame-Options", "DENY")
                .expectHeader().valueEquals("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'")
                .expectHeader().exists("Trace-Id")
                .expectBody().jsonPath("$.error.code").isEqualTo("AUTH_REQUIRED");
    }

    @Test
    void publicRouteHasNoNoStore() {
        client.get().uri(uri(PUBLIC_PATH)).exchange().expectStatus().isOk()
                .expectHeader().valueEquals("Cache-Control", "max-age=60")
                .expectHeader().valueEquals("X-Frame-Options", "DENY");
    }

    @Test
    void authHostGetsOnlyTraceId() {
        keycloak.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200)
                .withHeader("X-Frame-Options", "SAMEORIGIN")
                .withHeader("Content-Security-Policy", "frame-src 'self'").withBody("{}")));

        client.get().uri(uri("/realms/demo/.well-known/openid-configuration")).header("Host", AUTH_HOST)
                .exchange().expectStatus().isOk()
                .expectHeader().valueEquals("X-Frame-Options", "SAMEORIGIN")
                .expectHeader().valueEquals("Content-Security-Policy", "frame-src 'self'")
                .expectHeader().doesNotExist("Strict-Transport-Security")
                .expectHeader().doesNotExist("Referrer-Policy")
                .expectHeader().doesNotExist("X-Content-Type-Options")
                .expectHeader().doesNotExist("Cache-Control")
                .expectHeader().exists("Trace-Id");
    }

    @Test
    void refusalsCarryHeadersToo() {
        client.get().uri(uri("/api/v2/nowhere/patient/x")).exchange().expectStatus().isNotFound()
                .expectHeader().valueEquals("X-Frame-Options", "DENY")
                .expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
                .expectHeader().valueEquals("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'")
                .expectHeader().exists("Trace-Id");
    }
}

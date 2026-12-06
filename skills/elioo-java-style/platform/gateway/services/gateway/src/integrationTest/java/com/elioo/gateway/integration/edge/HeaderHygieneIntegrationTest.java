package com.elioo.gateway.integration.edge;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;

import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;
import com.github.tomakehurst.wiremock.http.HttpHeaders;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;

/**
 * What a service receives and what a client gets back, as WireMock sees it. The real security chain
 * arrives with the auth tasks; until then every request is let through.
 */
@Import(HeaderHygieneIntegrationTest.OpenSecurity.class)
class HeaderHygieneIntegrationTest extends AbstractGatewayIntegrationTest {

    private static final String AUTH_HOST = "auth.it.example";
    private static final String CLIENT_TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String PATH = "/api/v2/appointment/patient/x";

    @LocalServerPort
    private int port;

    @BeforeEach
    void reset() {
        resetServers();
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
    }

    /** Called on 127.0.0.1, so the address the gateway sees for the client is known. */
    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private LoggedRequest received() {
        List<LoggedRequest> requests = appointment.findAll(anyRequestedFor(anyUrl()));
        assertThat(requests).hasSize(1);
        return requests.get(0);
    }

    @Test
    void spoofableHeadersNeverReachAService() {
        client.get().uri(uri(PATH))
                .header("x-identity", "evil").header("x-roles", "admin")
                .header("traceparent", "00-" + CLIENT_TRACE + "-00f067aa0ba902b7-01")
                .header("tracestate", "a=b").header("baggage", "userId=evil")
                .header("Cookie", "SESSION=x").header("client-request-id", "forged")
                .exchange().expectStatus().isOk();

        HttpHeaders headers = received().getHeaders();
        for (String name : new String[] {"x-identity", "x-roles", "tracestate", "Cookie", "client-request-id"}) {
            assertThat(headers.getHeader(name).isPresent()).as(name).isFalse();
        }
        assertThat(headers.getHeader("baggage").isPresent() ? headers.getHeader("baggage").values().toString() : "")
                .doesNotContain("evil");
        assertThat(headers.getHeader("traceparent").isPresent() ? headers.getHeader("traceparent").firstValue() : "")
                .doesNotContain(CLIENT_TRACE);
    }

    @Test
    void plainUserIdHeaderNeverReachesAService() {
        for (String name : new String[] {"userId", "userid", "USERID", "UserId"}) {
            resetServers();
            appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200)));

            client.get().uri(uri(PATH)).header(name, "evil").exchange().expectStatus().isOk();

            assertThat(received().getHeaders().getHeader("userId").isPresent()).as(name).isFalse();
        }
    }

    @Test
    void plainUserIdHeaderNeverReachesKeycloak() {
        keycloak.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("{}")));

        client.get().uri(uri("/realms/demo/.well-known/openid-configuration")).header("Host", AUTH_HOST)
                .header("x-identity", "evil").header("userId", "evil").exchange().expectStatus().isOk();

        LoggedRequest request = keycloak.findAll(anyRequestedFor(anyUrl())).get(0);
        assertThat(request.getHeaders().getHeader("userId").isPresent()).isFalse();
        assertThat(request.getHeaders().getHeader("x-identity").isPresent()).isFalse();
    }

    @Test
    void noTraceIdHeaderDownstream() {
        client.get().uri(uri(PATH)).header("trace-id", "client-1").exchange().expectStatus().isOk();

        assertThat(received().getHeaders().getHeader("trace-id").isPresent()).isFalse();
    }

    @Test
    void clientRequestIdForwarded() {
        client.get().uri(uri(PATH)).header("trace-id", "client-1").exchange().expectStatus().isOk();

        assertThat(received().getHeaders().getHeader("client-request-id").firstValue()).isEqualTo("client-1");
    }

    @Test
    void unsafeClientRequestIdIsNotForwarded() {
        client.get().uri(uri(PATH)).header("trace-id", "a".repeat(65)).exchange().expectStatus().isOk();

        assertThat(received().getHeaders().getHeader("client-request-id").isPresent()).isFalse();
    }

    @Test
    void forwardedHeadersRewritten() {
        client.get().uri(uri(PATH))
                .header("X-Forwarded-For", "1.1.1.1").header("X-Forwarded-Host", "evil.example")
                .header("X-Forwarded-Proto", "https").header("X-Forwarded-Port", "1")
                .header("Forwarded", "for=1.1.1.1")
                .exchange().expectStatus().isOk();

        HttpHeaders headers = received().getHeaders();
        assertThat(headers.getHeader("X-Forwarded-For").values()).containsExactly("127.0.0.1");
        assertThat(headers.getHeader("X-Forwarded-Host").values()).containsExactly("127.0.0.1:" + port);
        assertThat(headers.getHeader("X-Forwarded-Proto").values()).containsExactly("http");
        assertThat(headers.getHeader("X-Forwarded-Port").isPresent()).isFalse();
        assertThat(headers.getHeader("Forwarded").isPresent()).isFalse();
    }

    @Test
    void setCookieFromServiceRemoved() {
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200)
                .withHeader("Set-Cookie", "SESSION=evil; Path=/").withBody("ok")));

        client.get().uri(uri(PATH)).exchange().expectStatus().isOk()
                .expectHeader().doesNotExist("Set-Cookie");
    }

    @Test
    void keycloakCookiesPassOnAuthHostOnly() {
        keycloak.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200)
                .withHeader("Set-Cookie", "KC_RESTART=y; Path=/").withBody("{}")));

        client.get().uri(uri("/realms/demo/.well-known/openid-configuration")).header("Host", AUTH_HOST)
                .header("Cookie", "KC_RESTART=x").exchange().expectStatus().isOk()
                .expectHeader().valueEquals("Set-Cookie", "KC_RESTART=y; Path=/");
        assertThat(keycloak.findAll(anyRequestedFor(anyUrl())).get(0).getHeaders().getHeader("Cookie").firstValue())
                .isEqualTo("KC_RESTART=x");

        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200)
                .withHeader("Set-Cookie", "KC_RESTART=y; Path=/")));
        client.get().uri(uri(PATH)).header("Cookie", "KC_RESTART=x").exchange().expectStatus().isOk()
                .expectHeader().doesNotExist("Set-Cookie");
        assertThat(received().getHeaders().getHeader("Cookie").isPresent()).isFalse();
    }

    @Test
    void idempotencyKeyPassesWhenValid() {
        client.post().uri(uri(PATH)).header("Idempotency-Key", "key_1-A").exchange().expectStatus().isOk();

        assertThat(received().getHeaders().getHeader("Idempotency-Key").firstValue()).isEqualTo("key_1-A");
    }

    @Test
    void invalidIdempotencyKeyIsRefusedInTheEnvelopeWithTheTraceId() {
        client.post().uri(uri(PATH)).header("Idempotency-Key", "a b").exchange()
                .expectStatus().isBadRequest()
                .expectHeader().exists("Trace-Id")
                .expectBody().jsonPath("$.error.code").isEqualTo("FIELD_INVALID")
                .jsonPath("$.meta.requestId").value(id -> assertThat(id).isNotNull());

        assertThat(appointment.findAll(anyRequestedFor(anyUrl()))).isEmpty();
    }

    @Test
    void firewallRefusalCarriesTheTraceId() {
        client.get().uri(URI.create("http://127.0.0.1:" + port + "/api/v2/appointment/patient/..%2F..%2Fx"))
                .exchange().expectStatus().isNotFound()
                .expectHeader().exists("Trace-Id");
    }

    @TestConfiguration
    static class OpenSecurity {

        @Bean
        SecurityWebFilterChain openSecurity(ServerHttpSecurity http) {
            return http.authorizeExchange(e -> e.anyExchange().permitAll())
                    .csrf(ServerHttpSecurity.CsrfSpec::disable)
                    .build();
        }
    }
}

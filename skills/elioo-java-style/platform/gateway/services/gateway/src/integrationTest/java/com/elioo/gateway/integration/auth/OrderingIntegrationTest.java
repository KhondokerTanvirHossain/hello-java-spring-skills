package com.elioo.gateway.integration.auth;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.security.web.server.WebFilterChainProxy;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.server.WebFilter;

import com.elioo.gateway.edge.HeaderHygieneFilter;
import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;
import com.elioo.gateway.support.FakeKeycloak;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;

/**
 * The order the spec fixes (§9): what a client sends and must never be believed is gone before
 * Spring Security's chain runs, and nothing in that chain takes it for an identity.
 */
@TestPropertySource(properties = {
    "elioo.gateway.rate-limits.ip.replenish-rate=1",
    "elioo.gateway.rate-limits.ip.burst-capacity=600",
    "elioo.gateway.rate-limits.ip.requested-tokens=60"
})
class OrderingIntegrationTest extends AbstractGatewayIntegrationTest {

    private static final String PATH = "/api/v2/appointment/patient/x";
    private static final String PUBLIC_PATH = "/api/v2/appointment/public/x";

    @Autowired
    private ApplicationContext context;

    @BeforeEach
    void reset() {
        flushRedis();
        resetServers();
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
    }

    @AfterEach
    void clean() {
        flushRedis();
    }

    @Test
    void spoofedXIdentityIsGoneBeforeSecurity() {
        // The WebFilters in the order the HTTP handler runs them: header hygiene is ahead of security.
        List<WebFilter> filters = context.getBeanProvider(WebFilter.class).orderedStream().toList();
        int hygiene = indexOf(filters, HeaderHygieneFilter.class);
        int security = indexOf(filters, WebFilterChainProxy.class);
        assertThat(hygiene).isNotNegative().isLessThan(security);

        // A spoofed identity is no identity: without a token the request is refused.
        client.get().uri(PATH).header("x-identity", "u1").header("x-roles", "admin").header("userId", "u1")
                .header("baggage", "userId=u1").exchange()
                .expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.error.code").isEqualTo("AUTH_REQUIRED");
        assertThat(appointment.findAll(anyRequestedFor(anyUrl()))).isEmpty();

        // With a token, the service sees the token's subject only, and none of the spoofed headers.
        client.get().uri(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + activeToken("u2"))
                .header("x-identity", "u1").header("x-roles", "admin").header("userId", "u1")
                .exchange().expectStatus().isOk();
        List<LoggedRequest> calls = appointment.findAll(anyRequestedFor(anyUrl()));
        assertThat(calls).hasSize(1);
        var received = calls.get(0).getHeaders();
        assertThat(received.getHeader("x-identity").isPresent()).isFalse();
        assertThat(received.getHeader("x-roles").isPresent()).isFalse();
        assertThat(received.getHeader("userId").isPresent()).isFalse();
        assertThat(received.getHeader("baggage").values()).containsExactly("userId=u2");
    }

    /**
     * The per-IP limit is ahead of the token check: a client over its limit is refused 429 without the auth
     * server being asked, even with a token that would be active. The refusal on a token route still carries
     * {@code Cache-Control: no-store} and the security headers.
     */
    @Test
    void ipLimitRunsBeforeTokenCheck() {
        String token = activeToken("u3");
        // 10 requests a minute: a request costs 60 tokens and 1 refills a second, so nothing refills in a test.
        for (int i = 0; i < 10; i++) {
            client.get().uri(PUBLIC_PATH).exchange().expectStatus().isOk();
        }

        client.get().uri(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + token).exchange()
                .expectStatus().isEqualTo(429)
                .expectHeader().exists(HttpHeaders.RETRY_AFTER)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
                .expectHeader().valueEquals("X-Frame-Options", "DENY")
                .expectBody().jsonPath("$.error.code").isEqualTo("RATE_LIMITED");

        keycloak.verify(0, postRequestedFor(urlEqualTo(FakeKeycloak.INTROSPECT_PATH)));
        assertThat(appointment.findAll(anyRequestedFor(anyUrl()))).hasSize(10);
    }

    /**
     * The body limit is ahead of the token check: an oversize body is 413 without the auth server being asked
     * (not 401 for a missing token, nor 403 for a missing CSRF token), and no service is called.
     */
    @Test
    void oversizeBodyIs413BeforeTokenCheck() {
        String token = activeToken("u4");
        byte[] oversize = new byte[1024 * 1024 + 1];

        client.post().uri(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + token).bodyValue(oversize).exchange()
                .expectStatus().isEqualTo(413)
                .expectBody().jsonPath("$.error.code").isEqualTo("PAYLOAD_TOO_LARGE");
        client.post().uri(PATH).bodyValue(oversize).exchange()
                .expectStatus().isEqualTo(413);

        keycloak.verify(0, postRequestedFor(urlEqualTo(FakeKeycloak.INTROSPECT_PATH)));
        assertThat(appointment.findAll(anyRequestedFor(anyUrl()))).isEmpty();
    }

    private static int indexOf(List<WebFilter> filters, Class<?> type) {
        for (int i = 0; i < filters.size(); i++) {
            if (type.isInstance(filters.get(i))) {
                return i;
            }
        }
        return -1;
    }
}

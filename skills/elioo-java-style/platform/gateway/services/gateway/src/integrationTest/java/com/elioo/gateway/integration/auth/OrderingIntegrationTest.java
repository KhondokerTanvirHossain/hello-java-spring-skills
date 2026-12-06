package com.elioo.gateway.integration.auth;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.security.web.server.WebFilterChainProxy;
import org.springframework.web.server.WebFilter;

import com.elioo.gateway.edge.HeaderHygieneFilter;
import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;

/**
 * The order the spec fixes (§9): what a client sends and must never be believed is gone before
 * Spring Security's chain runs, and nothing in that chain takes it for an identity.
 */
class OrderingIntegrationTest extends AbstractGatewayIntegrationTest {

    private static final String PATH = "/api/v2/appointment/patient/x";

    @Autowired
    private ApplicationContext context;

    @BeforeEach
    void reset() {
        resetServers();
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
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

    private static int indexOf(List<WebFilter> filters, Class<?> type) {
        for (int i = 0; i < filters.size(); i++) {
            if (type.isInstance(filters.get(i))) {
                return i;
            }
        }
        return -1;
    }
}

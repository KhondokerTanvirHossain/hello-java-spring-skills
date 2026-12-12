package com.elioo.gateway.integration.route;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.support.RouteMetadataUtils;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;

/**
 * The documented environment variables {@code GATEWAY_CONNECT_TIMEOUT_MS} and {@code GATEWAY_RESPONSE_TIMEOUT}
 * reach every route's metadata, which is what Netty's routing filter reads; the global
 * {@code spring.cloud.gateway...httpclient} values are only its fallback and never reach a route here.
 * {@code appointment} has no {@code response-timeout} of its own (application-it.yml), so it takes the default.
 */
class UpstreamTimeoutSettingsIntegrationTest extends AbstractGatewayIntegrationTest {

    @Autowired
    private RouteLocator routes;

    @DynamicPropertySource
    static void environment(DynamicPropertyRegistry r) {
        r.add("GATEWAY_CONNECT_TIMEOUT_MS", () -> "250");
        r.add("GATEWAY_RESPONSE_TIMEOUT", () -> "700ms");
    }

    @BeforeEach
    void reset() {
        resetServers();
    }

    private Map<String, Object> metadata(String routeId) {
        Route route = routes.getRoutes().filter(r -> r.getId().equals(routeId)).blockFirst();
        assertThat(route).as(routeId).isNotNull();
        return route.getMetadata();
    }

    @Test
    void theEnvironmentsTimeoutsReachTheRoutesMetadata() {
        assertThat(metadata("appointment"))
                .containsEntry(RouteMetadataUtils.CONNECT_TIMEOUT_ATTR, 250L)
                .containsEntry(RouteMetadataUtils.RESPONSE_TIMEOUT_ATTR, 700L);
        // a slow route keeps its own timeout; only the connect timeout is the environment's
        assertThat(metadata("appointment:GET /api/v1/appointment/admin/reports/**"))
                .containsEntry(RouteMetadataUtils.CONNECT_TIMEOUT_ATTR, 250L)
                .containsEntry(RouteMetadataUtils.RESPONSE_TIMEOUT_ATTR, 30_000L);
    }

    @Test
    void theDefaultResponseTimeoutCutsASlowService() {
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withFixedDelay(2000).withBody("late")));

        client.get().uri("/api/v2/appointment/public/x").exchange()
                .expectStatus().isEqualTo(504).expectBody().jsonPath("$.error.code").isEqualTo("UPSTREAM_TIMEOUT");
    }
}

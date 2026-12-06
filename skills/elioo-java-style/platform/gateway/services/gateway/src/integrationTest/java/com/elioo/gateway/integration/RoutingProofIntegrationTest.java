package com.elioo.gateway.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;

/**
 * The proof that Spring Cloud Gateway 5.1.0 routes on Boot 4.1.3: a test-only route sends
 * {@code /proof/**} to the appointment server. Superseded by the routing test of the route table.
 */
@Import(RoutingProofIntegrationTest.ProofRoutes.class)
class RoutingProofIntegrationTest extends AbstractGatewayIntegrationTest {

    @BeforeEach
    void stubService() {
        resetServers();
        appointment.stubFor(get(urlEqualTo("/proof/ping"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"ok\":true}")));
    }

    @Test
    void routesToADownstreamService() {
        client.get().uri("/proof/ping").exchange()
                .expectStatus().isOk()
                .expectBody(String.class).isEqualTo("{\"ok\":true}");

        appointment.verify(1, getRequestedFor(urlEqualTo("/proof/ping")));
    }

    @TestConfiguration
    static class ProofRoutes {

        @Bean
        RouteLocator proofRoutes(RouteLocatorBuilder builder) {
            return builder.routes()
                    .route("proof", r -> r.path("/proof/**").uri(appointment.baseUrl()))
                    .build();
        }

        /** The proof is about routing: the security chain of the real gateway comes later. */
        @Bean
        SecurityWebFilterChain proofSecurity(ServerHttpSecurity http) {
            return http.authorizeExchange(e -> e.anyExchange().permitAll())
                    .csrf(ServerHttpSecurity.CsrfSpec::disable)
                    .build();
        }
    }
}

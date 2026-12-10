package com.elioo.gateway.integration.tenant;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlMatching;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;

import com.elioo.gateway.edge.GatewayAttributes;
import com.elioo.gateway.tenant.TenantRecord;
import com.github.tomakehurst.wiremock.client.WireMock;

/** Route groups and host resolution, on the real chains with tenancy on. */
@Import(RouteGroupIntegrationTest.HostTenantEcho.class)
class RouteGroupIntegrationTest extends AbstractTenancyIntegrationTest {

    private static final String ACME = """
            {"id":"acme","name":"Acme","modes":["realm"],"identity":{"realm":"acme-realm"},
             "hosts":["acme.it.example"],"status":"active","plan":"standard","limits":{"requestsPerSecond":50},
             "updatedAt":"2026-12-08T10:00:00Z"}""";
    /** Any realm's introspection path: the token below is a tenant realm's, so no one path may be assumed. */
    private static final String INTROSPECTION = ".*/protocol/openid-connect/token/introspect";
    private static final String PATIENT = "/api/v2/appointment/patient/me";

    /** Copies the resolved host tenant into a response header, so a test can read it. */
    @TestConfiguration
    static class HostTenantEcho {
        @Bean
        GlobalFilter hostTenantEcho() {
            return new HostTenantEchoFilter();
        }
    }

    static final class HostTenantEchoFilter implements GlobalFilter, Ordered {
        @Override
        public reactor.core.publisher.Mono<Void> filter(org.springframework.web.server.ServerWebExchange exchange,
                org.springframework.cloud.gateway.filter.GatewayFilterChain chain) {
            Object tenant = exchange.getAttribute(GatewayAttributes.HOST_TENANT);
            if (tenant instanceof TenantRecord record) {
                exchange.getResponse().beforeCommit(() -> {
                    exchange.getResponse().getHeaders().set("X-Test-Host-Tenant", record.id());
                    return reactor.core.publisher.Mono.empty();
                });
            }
            return chain.filter(exchange);
        }

        @Override
        public int getOrder() {
            return Ordered.HIGHEST_PRECEDENCE;
        }
    }

    private String bearer;

    @BeforeEach
    void reset() {
        resetServers();
        tenant(ACME);
        // A tenant's own token: the gate refuses one that names no tenant, before the GlobalFilter that echoes the host tenant runs.
        bearer = "Bearer " + realmToken("acme-realm", "u1",
                java.util.Map.of("client_id", "web", "tenant_id", "acme", "tenant_mode", "realm"));
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
    }

    @Test
    void unknownHostIs404WithoutIntrospection() {
        client.get().uri(PATIENT).header("Host", "evil.it.example").header("Authorization", bearer).exchange()
                .expectStatus().isNotFound().expectBody().jsonPath("$.error.code").isEqualTo("HTTP_404");

        keycloak.verify(0, postRequestedFor(urlMatching(INTROSPECTION)));
        appointment.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void hostMatchIgnoresCaseAndPort() {
        client.get().uri(PATIENT).header("Host", "ACME.it.example:8443").header("Authorization", bearer).exchange()
                .expectHeader().valueEquals("X-Test-Host-Tenant", "acme");
    }

    @Test
    void routeInNoGroupIs404() {
        client.get().uri(PATIENT).header("Host", "api.it.example").header("Authorization", bearer).exchange()
                .expectStatus().isNotFound().expectBody().jsonPath("$.error.code").isEqualTo("HTTP_404");

        keycloak.verify(0, postRequestedFor(urlMatching(INTROSPECTION)));
        appointment.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void publicRouteNeedsNoGroup() {
        client.get().uri("/api/v2/appointment/public/x").header("Host", "api.it.example").exchange()
                .expectStatus().isOk();

        appointment.verify(1, getRequestedFor(urlEqualTo("/api/v2/appointment/public/x")));
    }

    @Test
    void authHostUntouched() {
        keycloak.stubFor(WireMock.get(urlEqualTo("/realms/demo/.well-known/openid-configuration"))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                        .withBody("{\"issuer\":\"x\"}")));

        client.get().uri("/realms/demo/.well-known/openid-configuration").header("Host", "auth.it.example")
                .exchange().expectStatus().isOk();

        keycloak.verify(1, getRequestedFor(urlEqualTo("/realms/demo/.well-known/openid-configuration")));
    }
}

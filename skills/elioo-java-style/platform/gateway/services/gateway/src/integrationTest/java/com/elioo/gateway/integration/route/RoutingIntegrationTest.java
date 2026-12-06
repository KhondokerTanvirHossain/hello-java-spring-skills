package com.elioo.gateway.integration.route;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;

import java.net.URI;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;

import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;
import com.github.tomakehurst.wiremock.client.WireMock;

/**
 * Routing on the real route table. The real security chain arrives with the auth tasks; until then
 * this test lets every request through, so that what it proves is routing alone.
 */
@Import(RoutingIntegrationTest.OpenSecurity.class)
class RoutingIntegrationTest extends AbstractGatewayIntegrationTest {

    private static final String AUTH_HOST = "auth.it.example";

    @LocalServerPort
    private int port;

    /** The path exactly as written, encoded characters and all: a path template would encode the percent. */
    private URI raw(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    @BeforeEach
    void reset() {
        resetServers();
    }

    @Test
    void routesWithPathUnchanged() {
        appointment.stubFor(get(urlEqualTo("/api/v2/appointment/patient/bookings/3f9c?from=2026-01-01&x=a%20b"))
                .willReturn(aResponse().withStatus(200).withBody("ok")));

        client.get().uri(raw("/api/v2/appointment/patient/bookings/3f9c?from=2026-01-01&x=a%20b"))
                .exchange().expectStatus().isOk();

        appointment.verify(1, getRequestedFor(urlEqualTo("/api/v2/appointment/patient/bookings/3f9c?from=2026-01-01&x=a%20b")));
    }

    @Test
    void versionDeploymentReceivesItsVersion() {
        healthRecord.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("v1")));
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("v2")));

        client.get().uri("/api/v1/appointment/patient/records").exchange()
                .expectStatus().isOk().expectBody(String.class).isEqualTo("v1");
        client.get().uri("/api/v2/appointment/patient/records").exchange()
                .expectStatus().isOk().expectBody(String.class).isEqualTo("v2");

        healthRecord.verify(1, anyRequestedFor(urlEqualTo("/api/v1/appointment/patient/records")));
        appointment.verify(1, anyRequestedFor(urlEqualTo("/api/v2/appointment/patient/records")));
    }

    @Test
    void slowRouteOnAVersionedPathReachesTheVersionsDeployment() {
        healthRecord.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("v1")));

        client.get().uri("/api/v1/appointment/admin/reports/monthly").exchange()
                .expectStatus().isOk().expectBody(String.class).isEqualTo("v1");

        healthRecord.verify(1, anyRequestedFor(urlEqualTo("/api/v1/appointment/admin/reports/monthly")));
        appointment.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void unknownServiceIs404WithoutCall() {
        client.get().uri("/api/v2/billing/patient/x").exchange()
                .expectStatus().isNotFound()
                .expectBody().jsonPath("$.error.code").isEqualTo("HTTP_404");

        appointment.verify(0, anyRequestedFor(anyUrl()));
        healthRecord.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void malformedPathIs404WithoutCall() {
        client.get().uri(raw("/api/v2/appointment/patient/..%2F..%2Fx")).exchange()
                .expectStatus().isNotFound()
                .expectBody().jsonPath("$.error.code").isEqualTo("HTTP_404");
        client.get().uri(raw("/api/v2/appointment/patient")).exchange().expectStatus().isNotFound();

        appointment.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void serviceResponsePassesThroughUntouched() {
        byte[] body = "{\"own\":\"error\",\"n\":1}".getBytes(StandardCharsets.UTF_8);
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(500)
                .withHeader("Content-Type", "application/x.own+json").withBody(body)));

        client.get().uri("/api/v2/appointment/patient/x").exchange()
                .expectStatus().isEqualTo(500)
                .expectHeader().contentType("application/x.own+json")
                .expectBody().consumeWith(r -> org.assertj.core.api.Assertions.assertThat(r.getResponseBody())
                        .isEqualTo(body));
    }

    @Test
    void authHostAllowlistedPathReachesKeycloak() {
        keycloak.stubFor(WireMock.get(urlEqualTo("/realms/demo/.well-known/openid-configuration"))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                        .withBody("{\"issuer\":\"x\"}")));

        client.get().uri("/realms/demo/.well-known/openid-configuration").header("Host", AUTH_HOST).exchange()
                .expectStatus().isOk().expectBody(String.class).isEqualTo("{\"issuer\":\"x\"}");

        keycloak.verify(1, getRequestedFor(urlEqualTo("/realms/demo/.well-known/openid-configuration"))
                .withHeader("Host", WireMock.equalTo(AUTH_HOST)));
    }

    @Test
    void authHostAdminIntrospectionAndRegistrationAre404WithoutCall() {
        for (String path : new String[] {
            "/admin/master/console/",
            "/realms/demo/protocol/openid-connect/token/introspect",
            "/realms/demo/clients-registrations/default",
            "/realms/master/protocol/openid-connect/token",
            "/realms/demo/login-actions/..%2F..%2Fadmin",
            "//admin/master/console" }) {
            client.get().uri(raw(path)).header("Host", AUTH_HOST).exchange()
                    .expectStatus().isNotFound();
        }

        keycloak.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void anApiPathOnTheAuthHostIsNotRouted() {
        client.get().uri("/api/v2/appointment/patient/x").header("Host", AUTH_HOST).exchange()
                .expectStatus().isNotFound();

        appointment.verify(0, anyRequestedFor(anyUrl()));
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

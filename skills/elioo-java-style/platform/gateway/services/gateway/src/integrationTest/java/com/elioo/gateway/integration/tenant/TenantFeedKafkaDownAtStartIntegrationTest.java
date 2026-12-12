package com.elioo.gateway.integration.tenant;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlMatching;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.Socket;
import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import com.elioo.gateway.support.HeldPort;

/** Kafka is not there when the gateway starts (Review Focus 5): it stays not ready and serves no tenant from an empty copy. */
@TestPropertySource(properties = "elioo.gateway.tenancy.feed-enabled=true")
class TenantFeedKafkaDownAtStartIntegrationTest extends AbstractTenancyIntegrationTest {

    /** Kafka's address: held for the JVM's life, never listening, so every connection is refused (guide §11). */
    private static final Socket KAFKA_DOWN = HeldPort.hold();

    @DynamicPropertySource
    static void kafkaDown(DynamicPropertyRegistry r) {
        r.add("elioo.gateway.tenancy.bootstrap-servers", () -> HeldPort.address(KAFKA_DOWN));
    }

    @Test
    void kafkaDownAtStartStaysNotReady() throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            management().get().uri("/actuator/health/readiness").exchange().expectStatus().isEqualTo(503);
            Thread.sleep(500);
        }

        assertThat(directory.caughtUp()).isFalse();
        tenantRouteIsNotReady();
    }

    /** The 503 half: a tenant route asked while the copy is empty and unread. */
    private void tenantRouteIsNotReady() {
        client.get().uri("/api/v2/appointment/patient/bookings")
                .header(HttpHeaders.HOST, "app.it.example")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + activeToken("u1"))
                .exchange().expectStatus().isEqualTo(503)
                .expectHeader().valueEquals("Retry-After", "5")
                .expectBody().jsonPath("$.error.code").isEqualTo("TENANT_NOT_READY");
    }

    /** Any realm's introspection path. */
    private static final String INTROSPECTION = ".*/protocol/openid-connect/token/introspect";

    private void stubServices() {
        resetServers();
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
    }

    private static void notReady(EntityExchangeResult<byte[]> result) {
        assertThat(result.getStatus().value()).isEqualTo(503);
        assertThat(result.getResponseHeaders().get(HttpHeaders.RETRY_AFTER)).containsExactly("5");
        assertThat(new String(result.getResponseBodyContent(), java.nio.charset.StandardCharsets.UTF_8))
                .contains("\"code\":\"TENANT_NOT_READY\"");
    }

    /**
     * Not caught up, no host is known to be a tenant's yet: a tenant's own token on its own host is 503, not 404, and
     * no realm is asked (RealmTokenCheck never sees a directory that is only partly read).
     */
    @Test
    void tenantHostBeforeCatchUpIs503WithoutIntrospection() {
        stubServices();
        String token = realmToken("t-acme", "u1",
                Map.of("client_id", "web", "tenant_id", "acme", "tenant_mode", "realm"));

        notReady(client.get().uri("/api/v2/appointment/patient/me").header(HttpHeaders.HOST, "acme.it.example")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token).exchange().expectBody().returnResult());

        keycloak.verify(0, postRequestedFor(urlMatching(INTROSPECTION)));
        appointment.verify(0, anyRequestedFor(anyUrl()));
    }

    /** A tenant realm's token on a shared host: 503 too, never 401 from a realm the copy does not hold yet. */
    @Test
    void tenantRealmTokenOnSharedHostBeforeCatchUpIs503() {
        stubServices();
        String token = realmToken("t-acme", "u1",
                Map.of("client_id", "web", "tenant_id", "acme", "tenant_mode", "realm"));

        notReady(client.get().uri("/api/v2/appointment/patient/me").header(HttpHeaders.HOST, "app.it.example")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token).exchange().expectBody().returnResult());

        keycloak.verify(0, postRequestedFor(urlMatching(INTROSPECTION)));
    }

    @Test
    void signInStartOnTenantHostBeforeCatchUpIs503() {
        stubServices();

        notReady(client.get().uri("/oauth2/authorization/keycloak").header(HttpHeaders.HOST, "acme.it.example")
                .exchange().expectHeader().doesNotExist(HttpHeaders.LOCATION).expectBody().returnResult());
        notReady(client.get().uri("/oauth2/authorization/tenant-acme").header(HttpHeaders.HOST, "app.it.example")
                .exchange().expectHeader().doesNotExist(HttpHeaders.LOCATION).expectBody().returnResult());
    }

    /** The shared realm's sign-in on a host a group names needs no tenant: it goes on. */
    @Test
    void sharedSignInOnNamedHostBeforeCatchUpGoesOn() {
        stubServices();

        client.get().uri("/oauth2/authorization/keycloak").header(HttpHeaders.HOST, "app.it.example").exchange()
                .expectStatus().isFound();
    }

    @Test
    void publicRouteBeforeCatchUpIsServed() {
        stubServices();

        client.get().uri("/api/v2/appointment/public/x").header(HttpHeaders.HOST, "api.it.example").exchange()
                .expectStatus().isOk();

        appointment.verify(1, getRequestedFor(urlEqualTo("/api/v2/appointment/public/x")));
    }

    /** On a host no setting names, which may be a tenant's, a public route waits too: 503, not 404. */
    @Test
    void publicRouteOnUnnamedHostBeforeCatchUpIs503() {
        stubServices();

        notReady(client.get().uri("/api/v2/appointment/public/x").header(HttpHeaders.HOST, "acme.it.example")
                .exchange().expectBody().returnResult());

        appointment.verify(0, anyRequestedFor(anyUrl()));
    }
}

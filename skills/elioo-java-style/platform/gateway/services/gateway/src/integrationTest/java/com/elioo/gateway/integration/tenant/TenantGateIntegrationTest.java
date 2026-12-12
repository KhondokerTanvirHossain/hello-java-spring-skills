package com.elioo.gateway.integration.tenant;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import com.elioo.gateway.auth.GuardedTokenCheck;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

/** The tenant gate on the real chains: what a tenant request is told, and what the service is sent. */
@ExtendWith(OutputCaptureExtension.class)
class TenantGateIntegrationTest extends AbstractTenancyIntegrationTest {

    private static final String PATIENT = "/api/v2/appointment/patient/me";
    private static final String DOCTOR = "/api/v2/appointment/doctor/patients";

    private static final String ACME = """
            {"id":"acme","name":"Acme","modes":["realm"],"identity":{"realm":"t-acme"},
             "hosts":["acme.it.example"],"status":"active","plan":"standard","limits":{"requestsPerSecond":50},
             "updatedAt":"2026-12-08T10:00:00Z"}""";
    private static final String BETA = """
            {"id":"beta","name":"Beta","modes":["organization"],"identity":{"organizationId":"org-beta"},
             "hosts":["beta.it.example"],"status":"active","plan":"standard","limits":{"requestsPerSecond":50},
             "updatedAt":"2026-12-08T10:00:00Z"}""";
    private static final String PARTNER = """
            {"id":"partner","name":"Partner","modes":["api-client"],"identity":{"clientIds":["api-partner"]},
             "hosts":["partner.it.example"],"status":"active","plan":"standard","limits":{"requestsPerSecond":50},
             "updatedAt":"2026-12-08T10:00:00Z"}""";
    private static final String FROZEN = """
            {"id":"frozen","name":"Frozen","modes":["realm"],"identity":{"realm":"t-frozen"},
             "hosts":["frozen.it.example"],"status":"suspended","plan":"standard","limits":{"requestsPerSecond":50},
             "updatedAt":"2026-12-08T10:00:00Z"}""";
    private static final String BUILDING = """
            {"id":"building","name":"Building","modes":["realm"],"identity":{"realm":"t-building"},
             "hosts":["building.it.example"],"status":"provisioning","plan":"standard","limits":{"requestsPerSecond":50},
             "updatedAt":"2026-12-08T10:00:00Z"}""";
    private static final String GONE = """
            {"id":"gone","name":"Gone","modes":["organization"],"identity":{"organizationId":"org-gone"},
             "hosts":["gone.it.example"],"status":"removed","plan":"standard","limits":{"requestsPerSecond":50},
             "updatedAt":"2026-12-08T10:00:00Z"}""";

    @Autowired
    private CircuitBreakerRegistry breakers;

    @BeforeEach
    void reset() {
        resetServers();
        breakers.circuitBreaker(GuardedTokenCheck.BREAKER_NAME).reset();
        for (String record : List.of(ACME, BETA, PARTNER, FROZEN, BUILDING, GONE)) {
            tenant(record);
        }
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
    }

    private static String acmeToken() {
        return realmToken("t-acme", "u1", Map.of("client_id", "web", "tenant_id", "acme", "tenant_mode", "realm"));
    }

    private static String betaToken() {
        return sharedToken("u2", Map.of("client_id", "web", "tenant_id", "beta", "tenant_mode", "organization",
                "organization", List.of("org-beta")));
    }

    private static String partnerToken() {
        return sharedToken("svc-1", Map.of("client_id", "api-partner", "tenant_id", "partner",
                "tenant_mode", "api-client"));
    }

    private static LoggedRequest relayed() {
        List<LoggedRequest> seen = appointment.findAll(anyRequestedFor(anyUrl()));
        assertThat(seen).hasSize(1);
        return seen.get(0);
    }

    @Test
    void realmTokenOnTenantHostRelayedUnchanged() {
        String token = acmeToken();

        client.get().uri(PATIENT).header("Host", "acme.it.example").header("Authorization", "Bearer " + token)
                .exchange().expectStatus().isOk();

        LoggedRequest request = relayed();
        assertThat(request.getHeader("Authorization")).isEqualTo("Bearer " + token);
        assertThat(request.containsHeader("X-Subject-Ref")).isFalse();
        assertThat(request.getHeader("baggage")).isEqualTo("userId=u1");
        for (String name : List.of("X-Tenant", "X-Tenant-Id", "Tenant-Id", "tenantId")) {
            assertThat(request.containsHeader(name)).as(name).isFalse();
        }
    }

    /**
     * One tenant realm refusing the gateway (its gateway client missing or disabled: introspection answers 401) is
     * 503 for that realm's callers, and does not open the one {@code auth-server} breaker for every other realm.
     */
    @Test
    void oneRealmRefusingTheGatewayLeavesTheOtherRealmsWorking() {
        String token = acmeToken();
        keycloak.stubFor(post(urlEqualTo(realmKeycloak("t-acme").introspectPath())).willReturn(aResponse().withStatus(401)));
        for (int i = 0; i < 12; i++) {
            client.get().uri(PATIENT).header("Host", "acme.it.example").header("Authorization", "Bearer " + token)
                    .exchange().expectStatus().isEqualTo(503).expectBody().jsonPath("$.error.code")
                    .isEqualTo("DOWNSTREAM_UNAVAILABLE");
        }

        client.get().uri(PATIENT).header("Host", "app.it.example").header("Authorization", "Bearer " + betaToken())
                .exchange().expectStatus().isOk();
        assertThat(breakers.circuitBreaker(GuardedTokenCheck.BREAKER_NAME).getState())
                .isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void organizationTokenOnSharedHostRelayed() {
        String token = betaToken();

        client.get().uri(PATIENT).header("Host", "app.it.example").header("Authorization", "Bearer " + token)
                .exchange().expectStatus().isOk();

        assertThat(relayed().getHeader("Authorization")).isEqualTo("Bearer " + token);
    }

    @Test
    void clientTokenWithSubjectRefRelaysRef() {
        String token = partnerToken();

        client.get().uri(DOCTOR).header("Host", "api.it.example").header("Authorization", "Bearer " + token)
                .header("X-Subject-Ref", "dr-001").exchange().expectStatus().isOk();

        LoggedRequest request = relayed();
        assertThat(request.getHeader("Authorization")).isEqualTo("Bearer " + token);
        assertThat(request.getHeaders().getHeader("X-Subject-Ref").values()).containsExactly("dr-001");
        assertThat(request.getHeaders().getHeader("baggage").values()).containsExactly("userId=ref%3Adr-001");
    }

    @Test
    void clientTokenWithTwoSubjectRefsIs400() {
        client.get().uri(DOCTOR).header("Host", "api.it.example").header("Authorization", "Bearer " + partnerToken())
                .header("X-Subject-Ref", "dr-001").header("X-Subject-Ref", "dr-002")
                .exchange().expectStatus().isBadRequest()
                .expectBody().jsonPath("$.error.code").isEqualTo("FIELD_INVALID");

        appointment.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void tenantIdMismatchIs401() {
        String token = realmToken("t-acme", "u1", Map.of("client_id", "web", "tenant_id", "beta", "tenant_mode", "realm"));

        client.get().uri(PATIENT).header("Host", "acme.it.example").header("Authorization", "Bearer " + token)
                .exchange().expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.error.code").isEqualTo("AUTH_REQUIRED");

        appointment.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void suspendedIs403() {
        String token = realmToken("t-frozen", "u1", Map.of("client_id", "web", "tenant_id", "frozen", "tenant_mode", "realm"));

        client.get().uri(PATIENT).header("Host", "frozen.it.example").header("Authorization", "Bearer " + token)
                .exchange().expectStatus().isForbidden()
                .expectBody().jsonPath("$.error.code").isEqualTo("TENANT_SUSPENDED");

        appointment.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void provisioningIs503WithRetryAfter5() {
        String token = realmToken("t-building", "u1",
                Map.of("client_id", "web", "tenant_id", "building", "tenant_mode", "realm"));

        client.get().uri(PATIENT).header("Host", "building.it.example").header("Authorization", "Bearer " + token)
                .exchange().expectStatus().isEqualTo(503)
                .expectHeader().valueEquals("Retry-After", "5")
                .expectBody().jsonPath("$.error.code").isEqualTo("TENANT_NOT_READY");
    }

    @Test
    void removedIs401() {
        String token = sharedToken("u3", Map.of("client_id", "web", "tenant_id", "gone", "tenant_mode", "organization",
                "organization", List.of("org-gone")));

        client.get().uri(PATIENT).header("Host", "app.it.example").header("Authorization", "Bearer " + token)
                .exchange().expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.error.code").isEqualTo("AUTH_REQUIRED");

        appointment.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void modeMismatchIs403() {
        client.get().uri(DOCTOR).header("Host", "api.it.example").header("Authorization", "Bearer " + betaToken())
                .exchange().expectStatus().isForbidden()
                .expectBody().jsonPath("$.error.code").isEqualTo("TENANT_MODE_MISMATCH");

        appointment.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void realmTokenOnOtherTenantsHostIs401() {
        client.get().uri(PATIENT).header("Host", "frozen.it.example").header("Authorization", "Bearer " + acmeToken())
                .exchange().expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.error.code").isEqualTo("AUTH_REQUIRED");

        appointment.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void gateRefusalKeepsTheTokenLive() {
        // R24: the token is live and the tenant is refused; introspection ran, nothing ended a session
        String token = realmToken("t-frozen", "u1", Map.of("client_id", "web", "tenant_id", "frozen", "tenant_mode", "realm"));

        client.get().uri(PATIENT).header("Host", "frozen.it.example").header("Authorization", "Bearer " + token)
                .exchange().expectStatus().isForbidden();

        keycloak.verify(1, postRequestedFor(urlEqualTo(realmKeycloak("t-frozen").introspectPath())));
    }

    @Test
    void accessLineCarriesTenantId(CapturedOutput output) {
        EntityExchangeResult<byte[]> result = client.get().uri(PATIENT).header("Host", "acme.it.example")
                .header("Authorization", "Bearer " + acmeToken()).exchange().expectStatus().isOk()
                .expectBody().returnResult();
        String traceId = result.getResponseHeaders().getFirst("Trace-Id");

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(accessLines(output, traceId)).hasSize(1));
        String line = accessLines(output, traceId).get(0);
        assertThat(line).contains("\"tenantId\":\"acme\"").contains("\"userId\":\"u1\"");
        assertThat(line.split("\"tenantId\"", -1)).as("tenantId appears once").hasSize(2);
    }

    /** The access lines of one request (the output holds every test's). */
    static List<String> accessLines(CapturedOutput output, String traceId) {
        return Arrays.stream(output.getAll().split("\n")).filter(line -> line.contains("\"message\":\"access "))
                .filter(line -> line.contains("\"traceId\":\"" + traceId + "\"")).toList();
    }
}

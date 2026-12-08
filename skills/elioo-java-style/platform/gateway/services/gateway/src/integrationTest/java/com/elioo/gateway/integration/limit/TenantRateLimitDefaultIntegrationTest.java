package com.elioo.gateway.integration.limit;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;

import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.TestPropertySource;

import com.elioo.gateway.integration.tenant.AbstractTenancyIntegrationTest;

/**
 * A tenant record with no limit takes the configured tenant rate: here a burst of two requests (a request costs
 * 60 tokens, 120 fit, and 1 refills a second, so nothing refills while the test runs).
 */
@TestPropertySource(properties = {
    "elioo.gateway.rate-limits.tenant.replenish-rate=1",
    "elioo.gateway.rate-limits.tenant.burst-capacity=120",
    "elioo.gateway.rate-limits.tenant.requested-tokens=60"
})
class TenantRateLimitDefaultIntegrationTest extends AbstractTenancyIntegrationTest {

    private static final String PATIENT = "/api/v2/appointment/patient/me";
    private static final String PLAIN = """
            {"id":"plain","name":"Plain","modes":["realm"],"identity":{"realm":"t-plain"},
             "hosts":["plain.it.example"],"status":"active","plan":"standard",
             "updatedAt":"2026-12-08T10:00:00Z"}""";

    @BeforeEach
    void reset() {
        flushRedis();
        resetServers();
        tenant(PLAIN);
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
    }

    @AfterEach
    void clean() {
        flushRedis();
    }

    @Test
    void defaultRateWhenRecordHasNone() {
        String token = realmToken("t-plain", "u1", Map.of("client_id", "web", "tenant_id", "plain", "tenant_mode", "realm"));
        for (int i = 0; i < 2; i++) {
            client.get().uri(PATIENT).header("Host", "plain.it.example").header("Authorization", "Bearer " + token)
                    .exchange().expectStatus().isOk();
        }

        client.get().uri(PATIENT).header("Host", "plain.it.example").header("Authorization", "Bearer " + token)
                .exchange().expectStatus().isEqualTo(429)
                .expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "60")
                .expectBody().jsonPath("$.error.code").isEqualTo("RATE_LIMITED");
    }
}

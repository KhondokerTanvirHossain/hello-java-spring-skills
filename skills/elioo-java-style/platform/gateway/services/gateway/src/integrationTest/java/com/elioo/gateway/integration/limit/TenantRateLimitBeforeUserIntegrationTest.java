package com.elioo.gateway.integration.limit;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import com.elioo.gateway.integration.tenant.AbstractTenancyIntegrationTest;

import io.micrometer.core.instrument.MeterRegistry;

/** The tenant layer (one request, then 60 s) answers before the user layer (100): the refusal is the tenant's, and the user bucket is not charged. */
@TestPropertySource(properties = {
    "elioo.gateway.rate-limits.tenant.replenish-rate=1",
    "elioo.gateway.rate-limits.tenant.burst-capacity=60",
    "elioo.gateway.rate-limits.tenant.requested-tokens=60",
    "elioo.gateway.rate-limits.user.replenish-rate=100",
    "elioo.gateway.rate-limits.user.burst-capacity=100"
})
class TenantRateLimitBeforeUserIntegrationTest extends AbstractTenancyIntegrationTest {

    private static final String PATIENT = "/api/v2/appointment/patient/me";
    private static final String PLAIN = """
            {"id":"plain","name":"Plain","modes":["realm"],"identity":{"realm":"t-plain"},
             "hosts":["plain.it.example"],"status":"active","plan":"standard",
             "updatedAt":"2026-12-08T10:00:00Z"}""";

    @Autowired
    private MeterRegistry meters;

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

    private double refused(String layer) {
        var counter = meters.find("gateway.ratelimit.refused").tag("layer", layer).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void runsBeforeUserLayer() {
        String token = realmToken("t-plain", "u1", Map.of("client_id", "web", "tenant_id", "plain", "tenant_mode", "realm"));
        double tenantBefore = refused("tenant");
        double userBefore = refused("user");

        client.get().uri(PATIENT).header("Host", "plain.it.example").header("Authorization", "Bearer " + token)
                .exchange().expectStatus().isOk();
        client.get().uri(PATIENT).header("Host", "plain.it.example").header("Authorization", "Bearer " + token)
                .exchange().expectStatus().isEqualTo(429);

        assertThat(refused("tenant") - tenantBefore).isEqualTo(1);
        assertThat(refused("user") - userBefore).isZero();
    }
}

package com.elioo.gateway.integration.limit;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import com.elioo.gateway.integration.tenant.AbstractTenancyIntegrationTest;

/**
 * A subject reference is unique only inside its tenant (T section 5.3): two partners that both name {@code dr-001}
 * have a user bucket each (3 requests here), so one cannot drain the other's.
 */
@TestPropertySource(properties = {
    "elioo.gateway.rate-limits.user.replenish-rate=1",
    "elioo.gateway.rate-limits.user.burst-capacity=180",
    "elioo.gateway.rate-limits.user.requested-tokens=60"
})
class SubjectRefBucketIntegrationTest extends AbstractTenancyIntegrationTest {

    private static final String DOCTOR = "/api/v2/appointment/doctor/patients";

    private static String partner(String slug) {
        return """
                {"id":"%s","name":"%s","modes":["api-client"],"identity":{"clientIds":["api-%s"]},
                 "hosts":["%s.it.example"],"status":"active","plan":"standard","limits":{"requestsPerSecond":1000},
                 "updatedAt":"2026-12-08T10:00:00Z"}""".formatted(slug, slug, slug, slug);
    }

    private static String token(String slug) {
        return sharedToken("svc-" + slug, Map.of("client_id", "api-" + slug, "tenant_id", slug,
                "tenant_mode", "api-client"));
    }

    @BeforeEach
    void reset() {
        flushRedis();
        resetServers();
        tenant(partner("partner-a"));
        tenant(partner("partner-b"));
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
    }

    @AfterEach
    void clean() {
        flushRedis();
    }

    private int call(String token, String ref) {
        return client.get().uri(DOCTOR).header("Host", "api.it.example").header("Authorization", "Bearer " + token)
                .header("X-Subject-Ref", ref).exchange().returnResult(String.class).getStatus().value();
    }

    @Test
    void sameRefInTwoTenantsHasTwoUserBuckets() throws Exception {
        String a = token("partner-a");
        String b = token("partner-b");
        for (int i = 0; i < 3; i++) {
            assertThat(call(a, "dr-001")).isEqualTo(200);
        }
        assertThat(call(a, "dr-001")).isEqualTo(429);

        assertThat(call(b, "dr-001")).isEqualTo(200);
        String keys = redis.execInContainer("redis-cli", "keys", "*").getStdout();
        assertThat(keys).contains("request_rate_limiter.{user.user:partner-a:ref:dr-001}.tokens")
                .contains("request_rate_limiter.{user.user:partner-b:ref:dr-001}.tokens")
                .doesNotContain("{user.user:ref:dr-001}");
    }
}

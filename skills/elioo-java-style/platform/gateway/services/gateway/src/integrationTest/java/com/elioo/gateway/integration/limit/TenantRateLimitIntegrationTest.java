package com.elioo.gateway.integration.limit;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;

import com.elioo.gateway.integration.tenant.AbstractTenancyIntegrationTest;
import com.elioo.gateway.limit.LimitProperties.Rate;
import com.elioo.gateway.limit.TenantRateLimitFilter;
import com.elioo.gateway.tenant.TenantMode;
import com.elioo.gateway.tenant.TenantRecord;
import com.elioo.gateway.tenant.TenantStatus;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * The tenant layer on the real application (default rate 100/200; the records here set their own). Every test
 * starts and ends with an empty Redis. The default-rate cases live in their own classes, as they need their own
 * properties.
 */
class TenantRateLimitIntegrationTest extends AbstractTenancyIntegrationTest {

    private static final String PATIENT = "/api/v2/appointment/patient/me";
    private static final String DOCTOR = "/api/v2/appointment/doctor/patients";
    private static final String PUBLIC_PATH = "/api/v2/appointment/public/x";

    private static final String ACME = """
            {"id":"acme","name":"Acme","modes":["realm"],"identity":{"realm":"t-acme"},
             "hosts":["acme.it.example"],"status":"active","plan":"standard","limits":{"requestsPerSecond":50},
             "updatedAt":"2026-12-08T10:00:00Z"}""";
    private static final String PARTNER = """
            {"id":"partner","name":"Partner","modes":["api-client"],"identity":{"clientIds":["api-partner"]},
             "hosts":["partner.it.example"],"status":"active","plan":"standard","limits":{"requestsPerSecond":2},
             "updatedAt":"2026-12-08T10:00:00Z"}""";

    @Autowired
    private MeterRegistry meters;

    @BeforeEach
    void reset() {
        flushRedis();
        resetServers();
        tenant(ACME);
        tenant(PARTNER);
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
    }

    @AfterEach
    void clean() {
        flushRedis();
    }

    private double count(String meter) {
        var counter = meters.find(meter).tag("layer", "tenant").counter();
        return counter == null ? 0 : counter.count();
    }

    private static String partnerToken() {
        return sharedToken("svc-1", Map.of("client_id", "api-partner", "tenant_id", "partner",
                "tenant_mode", "api-client"));
    }

    private static String acmeToken() {
        return realmToken("t-acme", "u1", Map.of("client_id", "web", "tenant_id", "acme", "tenant_mode", "realm"));
    }

    private int doctorCall(String token, String ref) {
        return client.get().uri(DOCTOR).header("Host", "api.it.example").header("Authorization", "Bearer " + token)
                .header("X-Subject-Ref", ref).exchange().returnResult(String.class).getStatus().value();
    }

    @Test
    void tenantLayerRefusesAfterBurst() {
        String token = partnerToken();
        double refusedBefore = count("gateway.ratelimit.refused");
        boolean refused = false;
        for (int i = 0; i < 30; i++) {
            var result = client.get().uri(DOCTOR).header("Host", "api.it.example")
                    .header("Authorization", "Bearer " + token).header("X-Subject-Ref", "dr-" + i)
                    .exchange().returnResult(String.class);
            if (result.getStatus().value() == 429) {
                refused = true;
                assertThat(result.getResponseHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("1");
            }
        }

        assertThat(refused).isTrue();
        assertThat(count("gateway.ratelimit.refused")).isGreaterThan(refusedBefore);
    }

    @Test
    void refusalIsTheEnvelope() {
        String token = partnerToken();
        for (int i = 0; i < 30; i++) {
            doctorCall(token, "dr-" + i);
        }

        client.get().uri(DOCTOR).header("Host", "api.it.example").header("Authorization", "Bearer " + token)
                .header("X-Subject-Ref", "dr-x").exchange().expectStatus().isEqualTo(429)
                .expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "1")
                .expectBody().jsonPath("$.error.code").isEqualTo("RATE_LIMITED");
    }

    @Test
    void otherTenantUnaffected() {
        String partner = partnerToken();
        for (int i = 0; i < 30; i++) {
            doctorCall(partner, "dr-" + i);
        }
        String acme = acmeToken();

        for (int i = 0; i < 30; i++) {
            client.get().uri(PATIENT).header("Host", "acme.it.example").header("Authorization", "Bearer " + acme)
                    .exchange().expectStatus().isOk();
        }
    }

    @Test
    void noTenantNoLayer() throws Exception {
        for (int i = 0; i < 3; i++) {
            client.get().uri(PUBLIC_PATH).header("Host", "api.it.example").exchange().expectStatus().isOk();
        }

        String keys = redis.execInContainer("redis-cli", "keys", "*").getStdout();
        // The limiter names a bucket {<layer>.<key>}: the tenant layer's would read {tenant.tenant:<slug>}.
        assertThat(keys).contains("request_rate_limiter.{ip.");
        assertThat(keys).doesNotContain("request_rate_limiter.{tenant");
    }

    @Test
    void tenantBucketIsKeyedBySlug() throws Exception {
        client.get().uri(PATIENT).header("Host", "acme.it.example").header("Authorization", "Bearer " + acmeToken())
                .exchange().expectStatus().isOk();

        assertThat(redis.execInContainer("redis-cli", "keys", "*").getStdout())
                .contains("request_rate_limiter.{tenant.tenant:acme}.tokens");
    }

    /** Redis paused (as RateLimitIntegrationTest does): the tenant layer gives up after 200 ms and lets the call through. */
    @Test
    void redisDownFailsOpen() {
        String token = acmeToken();
        double before = count("gateway.ratelimit.failopen");
        var docker = redis.getDockerClient();
        docker.pauseContainerCmd(redis.getContainerId()).exec();
        try {
            client.get().uri(PATIENT).header("Host", "acme.it.example").header("Authorization", "Bearer " + token)
                    .exchange().expectStatus().isOk();
        } finally {
            docker.unpauseContainerCmd(redis.getContainerId()).exec();
        }

        assertThat(count("gateway.ratelimit.failopen")).isGreaterThan(before);
    }

    @Test
    void forTenantUsesTheRecordsRateOrTheFallback() {
        Rate fallback = new Rate(100, 200, 1);
        TenantRecord with = new TenantRecord("a", Set.of(TenantMode.REALM), null, List.of(), TenantStatus.ACTIVE,
                OptionalInt.of(7), null);
        TenantRecord without = new TenantRecord("b", Set.of(TenantMode.REALM), null, List.of(), TenantStatus.ACTIVE,
                OptionalInt.empty(), null);

        assertThat(TenantRateLimitFilter.forTenant(with, fallback)).isEqualTo(new Rate(7, 14, 1));
        assertThat(TenantRateLimitFilter.forTenant(without, fallback)).isEqualTo(fallback);
    }
}

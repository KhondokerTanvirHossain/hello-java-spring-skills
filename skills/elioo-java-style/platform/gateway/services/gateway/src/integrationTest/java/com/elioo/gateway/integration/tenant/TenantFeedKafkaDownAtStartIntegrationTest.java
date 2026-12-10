package com.elioo.gateway.integration.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.TestPropertySource;

/** Kafka is not there when the gateway starts (Review Focus 5): it stays not ready and serves no tenant from an empty copy. */
@TestPropertySource(properties = {
    "elioo.gateway.tenancy.feed-enabled=true",
    "elioo.gateway.tenancy.bootstrap-servers=localhost:1"
})
class TenantFeedKafkaDownAtStartIntegrationTest extends AbstractTenancyIntegrationTest {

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
}

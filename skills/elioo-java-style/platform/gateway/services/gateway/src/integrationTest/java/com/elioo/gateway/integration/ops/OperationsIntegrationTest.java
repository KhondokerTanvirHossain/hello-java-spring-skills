package com.elioo.gateway.integration.ops;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;
import com.elioo.gateway.support.FakeKeycloak;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;

/**
 * Probes, the management port and the metrics. The suite's buckets are small (one request costs 60 of 120
 * tokens, so a third is refused) and the test's own address is a trusted proxy, so a forwarded client address
 * is believed and could leak into a metric.
 */
@TestPropertySource(properties = {
    "elioo.gateway.rate-limits.ip.replenish-rate=1",
    "elioo.gateway.rate-limits.ip.burst-capacity=120",
    "elioo.gateway.rate-limits.ip.requested-tokens=60",
    "elioo.gateway.trusted-proxies=127.0.0.1/32,::1/128"
})
class OperationsIntegrationTest extends AbstractGatewayIntegrationTest {

    private static final String PUBLIC_PATH = "/api/v2/appointment/public/x";
    private static final String CLIENT_IP = "203.0.113.77";

    @Autowired
    private Environment environment;
    @Autowired
    private MeterRegistry meters;

    @BeforeEach
    void reset() {
        flushRedis();
        resetServers();
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
    }

    /** The small buckets must not outlive the test: another suite's requests share this address and this Redis. */
    @AfterEach
    void cleanRedis() {
        flushRedis();
    }

    private WebTestClient management() {
        return WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + environment.getProperty("local.management.port"))
                .responseTimeout(Duration.ofSeconds(10)).build();
    }

    @Test
    void readinessIgnoresRedisAndAuthServer() {
        keycloak.stubFor(post(urlEqualTo(FakeKeycloak.INTROSPECT_PATH)).willReturn(aResponse().withStatus(500)));
        var docker = redis.getDockerClient();
        docker.pauseContainerCmd(redis.getContainerId()).exec();
        try {
            management().get().uri("/actuator/health/readiness").exchange()
                    .expectStatus().isOk()
                    .expectBody().jsonPath("$.status").isEqualTo("UP");
            management().get().uri("/actuator/health/liveness").exchange()
                    .expectStatus().isOk()
                    .expectBody().jsonPath("$.status").isEqualTo("UP");
        } finally {
            docker.unpauseContainerCmd(redis.getContainerId()).exec();
        }
    }

    @Test
    void managementNotOnTheTrafficPort() {
        client.get().uri("/actuator/health").exchange()
                .expectStatus().isNotFound()
                .expectBody().jsonPath("$.error.code").isEqualTo("HTTP_404");
    }

    @Test
    void gatewayRouteMetricTaggedWithRouteId() {
        client.get().uri(PUBLIC_PATH).exchange().expectStatus().isOk();

        assertThat(meters.find("spring.cloud.gateway.requests").tag("routeId", "appointment").timer())
                .as("the route's own timer").isNotNull();
    }

    @Test
    void breakerStateMetricPresent() {
        client.get().uri(PUBLIC_PATH).exchange().expectStatus().isOk();

        assertThat(meters.find("resilience4j.circuitbreaker.state").tag("name", "appointment").gauges())
                .isNotEmpty();
    }

    @Test
    void rateLimitRefusalMetric() {
        double before = refusals();
        for (int i = 0; i < 2; i++) {
            client.get().uri(PUBLIC_PATH).exchange().expectStatus().isOk();
        }
        client.get().uri(PUBLIC_PATH).exchange().expectStatus().isEqualTo(429);

        assertThat(refusals()).isEqualTo(before + 1);
    }

    private double refusals() {
        return meters.find("gateway.ratelimit.refused").tag("layer", "ip").counters().stream()
                .mapToDouble(counter -> counter.count()).sum();
    }

    @Test
    void clientIpNeverATagValue() {
        client.get().uri(PUBLIC_PATH).header("X-Forwarded-For", CLIENT_IP).exchange().expectStatus().isOk();
        client.get().uri(PUBLIC_PATH).header("X-Forwarded-For", CLIENT_IP).exchange().expectStatus().isOk();
        client.get().uri(PUBLIC_PATH).header("X-Forwarded-For", CLIENT_IP).exchange().expectStatus().isEqualTo(429);

        assertThat(meters.getMeters()).extracting(Meter::getId)
                .flatExtracting(id -> id.getTags().stream().map(Tag::getValue).toList())
                .noneMatch(value -> value.contains(CLIENT_IP) || value.equals("127.0.0.1") || value.equals("::1"));
    }
}

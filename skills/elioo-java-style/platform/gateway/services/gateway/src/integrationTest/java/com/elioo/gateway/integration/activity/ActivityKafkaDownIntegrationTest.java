package com.elioo.gateway.integration.activity;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.net.Socket;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;
import com.elioo.gateway.support.HeldPort;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Kafka is not there (the bootstrap is a held loopback port that never listens) and the queue holds 50: requests still answer
 * at once, and what cannot be sent or queued is dropped and counted.
 */
@TestPropertySource(properties = {
    "elioo.gateway.activity.enabled=true",
    "elioo.gateway.activity.queue-capacity=50",
    "elioo.gateway.rate-limits.ip.replenish-rate=100000",
    "elioo.gateway.rate-limits.ip.burst-capacity=100000"
})
class ActivityKafkaDownIntegrationTest extends AbstractGatewayIntegrationTest {

    /** Kafka's address: held for the JVM's life, never listening, so every connection is refused (guide §11). */
    private static final Socket KAFKA_DOWN = HeldPort.hold();

    @DynamicPropertySource
    static void kafkaDown(DynamicPropertyRegistry r) {
        r.add("elioo.gateway.activity.bootstrap-servers", () -> HeldPort.address(KAFKA_DOWN));
    }

    private static final String PUBLIC_PATH = "/api/v2/appointment/public/x";

    @LocalServerPort
    private int port;

    @Autowired
    private MeterRegistry meters;

    @BeforeEach
    void reset() {
        resetServers();
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
    }

    /** The 200-request bursts leave this client's buckets behind; no later test inherits them. */
    @AfterEach
    void clean() {
        flushRedis();
    }

    private double dropped(String reason) {
        Counter counter = meters.find("activity.dropped").tag("reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    private long timedRequestMillis() {
        long start = System.nanoTime();
        client.get().uri(URI.create("http://127.0.0.1:" + port + PUBLIC_PATH)).exchange().expectStatus().isOk();
        return (System.nanoTime() - start) / 1_000_000;
    }

    @Test
    void kafkaDownNeverSlowsARequest() {
        double failedBefore = dropped("send_failed");
        for (int i = 0; i < 20; i++) {
            timedRequestMillis();
        }
        List<Long> millis = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            millis.add(timedRequestMillis());
        }
        Collections.sort(millis);

        assertThat(millis.get(197)).as("p99 of 200 requests, ms").isLessThan(200);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(
                () -> assertThat(dropped("send_failed") - failedBefore).isGreaterThanOrEqualTo(1));
    }

    @Test
    void queueFullDropsCounted() {
        double fullBefore = dropped("queue_full");
        for (int i = 0; i < 200; i++) {
            timedRequestMillis();
        }

        // 50 wait in the queue and the sender takes one a second: nearly all of the rest is dropped
        assertThat(dropped("queue_full") - fullBefore).isGreaterThanOrEqualTo(100);
    }
}

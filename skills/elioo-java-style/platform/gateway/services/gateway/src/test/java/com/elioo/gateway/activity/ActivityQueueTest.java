package com.elioo.gateway.activity;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class ActivityQueueTest {

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private static ActivityRecord record(String path) {
        return new ActivityRecord(Instant.EPOCH, null, "GET", path, 200, 1, "t", "10.0.0.1", null, null, "g", null);
    }

    @Test
    void fullQueueDropsAndCounts() throws InterruptedException {
        ActivityQueue queue = new ActivityQueue(2, meters);

        assertThat(queue.offer(record("/a"))).isTrue();
        assertThat(queue.offer(record("/b"))).isTrue();
        assertThat(queue.offer(record("/c"))).isFalse();

        assertThat(meters.get("activity.dropped").tag("reason", "queue_full").counter().count()).isEqualTo(1.0);
        assertThat(queue.poll(Duration.ZERO).route()).isEqualTo("/a");
    }

    @Test
    void emptyQueuePollsNullAfterTheWait() throws InterruptedException {
        assertThat(new ActivityQueue(2, meters).poll(Duration.ofMillis(10))).isNull();
    }

    @Test
    void keyIsTheUserElseTheAddress() {
        assertThat(record("/a").key()).isEqualTo("10.0.0.1");
        assertThat(new ActivityRecord(Instant.EPOCH, "u1", "GET", "/", 200, 1, "t", "10.0.0.1", null, null, "g", null).key())
                .isEqualTo("u1");
    }
}

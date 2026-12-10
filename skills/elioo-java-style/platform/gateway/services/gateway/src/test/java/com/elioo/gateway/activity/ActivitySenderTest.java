package com.elioo.gateway.activity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.producer.Callback;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import tools.jackson.databind.json.JsonMapper;

class ActivitySenderTest {

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final ActivityQueue queue = new ActivityQueue(100, meters);
    private ActivitySender sender;

    @AfterEach
    void stopSender() {
        if (sender != null) {
            sender.stop();
        }
    }

    private static ActivityRecord record(String user) {
        return new ActivityRecord(Instant.EPOCH, user, "GET", "/x", 200, 1, "t", "10.0.0.1", null, null, "g", null);
    }

    private static ActivityRecord tenantRecord(String user) {
        return new ActivityRecord(Instant.EPOCH, user, "GET", "/x", 200, 1, "t", "10.0.0.1", null, null, "g", "acme");
    }

    private ActivitySender sender(MockProducer<String, String> producer) {
        sender = new ActivitySender(queue, producer, "gateway.activity.v1", JsonMapper.builder().build(), meters);
        return sender;
    }

    private static MockProducer<String, String> mock(boolean autoComplete) {
        return new MockProducer<>(autoComplete, null, new StringSerializer(), new StringSerializer());
    }

    private double count(String name, String... tags) {
        var counter = meters.find(name).tags(tags).counter();
        return counter == null ? 0 : counter.count();
    }

    private static boolean senderThreadAlive() {
        return Thread.getAllStackTraces().keySet().stream()
                .anyMatch(t -> ActivitySender.THREAD_NAME.equals(t.getName()) && t.isAlive());
    }

    /** A producer whose first send waits on {@code release}, so what is queued meanwhile can only go out by draining. */
    private static MockProducer<String, String> holdingFirstSend(CountDownLatch entered, CountDownLatch release) {
        return new MockProducer<>(true, null, new StringSerializer(), new StringSerializer()) {
            private boolean first = true;

            @Override
            public synchronized Future<RecordMetadata> send(ProducerRecord<String, String> record, Callback callback) {
                if (first) {
                    first = false;
                    entered.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return super.send(record, callback);
            }
        };
    }

    @Test
    @Timeout(20)
    void queuedRecordsAreDrainedOnStopWithTheirHeaders() throws InterruptedException {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        MockProducer<String, String> producer = holdingFirstSend(entered, release);
        ActivitySender started = sender(producer);
        started.start();
        queue.offer(record("u1"));
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        queue.offer(record("u2"));
        queue.offer(record(null));

        Thread stopper = new Thread(started::stop);
        stopper.start();
        await().atMost(Duration.ofSeconds(2)).until(() -> !started.isRunning());
        release.countDown();
        stopper.join(10_000);

        assertThat(producer.history()).extracting(ProducerRecord::key).containsExactlyInAnyOrder("u1", "u2", "10.0.0.1");
        ProducerRecord<String, String> first = producer.history().get(0);
        assertThat(first.topic()).isEqualTo("gateway.activity.v1");
        assertThat(new String(first.headers().lastHeader("ce_type").value(), StandardCharsets.UTF_8))
                .isEqualTo("gateway.activity.recorded");
        assertThat(count("activity.sent")).isEqualTo(3);
        assertThat(producer.closed()).isTrue();
    }

    @Test
    void senderThreadExitsAfterStop() {
        ActivitySender started = sender(mock(true));
        started.start();
        await().atMost(Duration.ofSeconds(2)).until(ActivitySenderTest::senderThreadAlive);

        started.stop();

        await().atMost(Duration.ofSeconds(2)).until(() -> !senderThreadAlive());
    }

    @Test
    void sendThatThrowsDropsAndCounts() {
        MockProducer<String, String> producer = new MockProducer<>(true, null, new StringSerializer(),
                new StringSerializer()) {
            @Override
            public synchronized Future<RecordMetadata> send(ProducerRecord<String, String> record, Callback callback) {
                throw new org.apache.kafka.common.errors.TimeoutException("max.block.ms");
            }
        };
        ActivitySender started = sender(producer);
        started.start();
        queue.offer(record("u1"));

        await().atMost(Duration.ofSeconds(2))
                .untilAsserted(() -> assertThat(count("activity.dropped", "reason", "send_failed")).isEqualTo(1));
        assertThat(count("activity.sent")).isZero();
    }

    @Test
    void failedCallbackDropsAndCounts() {
        MockProducer<String, String> producer = mock(false);
        ActivitySender started = sender(producer);
        started.start();
        queue.offer(record("u1"));
        await().atMost(Duration.ofSeconds(2)).until(() -> !producer.history().isEmpty());

        producer.errorNext(new RuntimeException("broker gone"));

        assertThat(count("activity.dropped", "reason", "send_failed")).isEqualTo(1);
        assertThat(count("activity.sent")).isZero();
    }

    @Test
    @Timeout(20)
    void stopReturnsWithinItsBoundWhenSendBlocks() throws InterruptedException {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch entered = new CountDownLatch(1);
        MockProducer<String, String> producer = new MockProducer<>(true, null, new StringSerializer(),
                new StringSerializer()) {
            @Override
            public synchronized Future<RecordMetadata> send(ProducerRecord<String, String> record, Callback callback) {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return super.send(record, callback);
            }
        };
        ActivitySender started = sender(producer);
        started.start();
        queue.offer(record("u1"));
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();

        long begin = System.nanoTime();
        started.stop();
        Duration took = Duration.ofNanos(System.nanoTime() - begin);
        release.countDown();

        assertThat(took).isLessThan(Duration.ofMillis(7500));
        await().atMost(Duration.ofSeconds(2)).until(() -> !senderThreadAlive());
    }

    private ProducerRecord<String, String> sentOne(MockProducer<String, String> producer, ActivityRecord record) {
        ActivitySender started = sender(producer);
        started.start();
        queue.offer(record);
        await().atMost(Duration.ofSeconds(2)).until(() -> !producer.history().isEmpty());
        return producer.history().get(0);
    }

    @Test
    void tenantHeaderAndKey() {
        ProducerRecord<String, String> sent = sentOne(mock(true), tenantRecord("u1"));

        assertThat(new String(sent.headers().lastHeader("tenant-id").value(), StandardCharsets.UTF_8))
                .isEqualTo("acme");
        assertThat(sent.key()).isEqualTo("acme:u1");
        assertThat(sent.value()).contains("\"tenantId\":\"acme\"");
    }

    @Test
    void noTenantNoHeader() {
        ProducerRecord<String, String> sent = sentOne(mock(true), record("u1"));

        assertThat(sent.headers().lastHeader("tenant-id")).isNull();
        assertThat(sent.key()).isEqualTo("u1");
        assertThat(sent.value()).doesNotContain("tenantId");
    }

    @Test
    void noUserKeyIsTenantAndIp() {
        ProducerRecord<String, String> sent = sentOne(mock(true), tenantRecord(null));

        assertThat(sent.key()).isEqualTo("acme:10.0.0.1");
    }
}

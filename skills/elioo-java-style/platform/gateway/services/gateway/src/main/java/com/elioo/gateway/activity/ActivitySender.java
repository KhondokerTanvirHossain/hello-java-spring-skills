package com.elioo.gateway.activity;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.context.SmartLifecycle;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.json.JsonMapper;

/**
 * The one thread that talks to Kafka (A§5.6): it takes a record from the queue, sends it and goes on. A
 * send that fails, or cannot even start (the producer waits at most {@code max.block.ms}), drops the record
 * and counts it; nothing is retried here. No request thread ever reaches the producer.
 *
 * <p>The {@code ce_*} headers follow the platform's event convention and are informational: the audit
 * service reads the value only.
 */
@Slf4j
public final class ActivitySender implements SmartLifecycle {

    /** Below the web server's shutdown phases, so the sender stops after them and drains what is left. */
    public static final int PHASE = Integer.MAX_VALUE - 4096;

    static final String THREAD_NAME = "elioo-activity-sender";
    private static final Duration POLL = Duration.ofMillis(100);
    private static final Duration DRAIN = Duration.ofSeconds(5);
    private static final Duration CLOSE = Duration.ofSeconds(2);

    private final ActivityQueue queue;
    private final Producer<String, String> producer;
    private final String topic;
    private final JsonMapper json;
    private final MeterRegistry meters;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Thread thread;

    public ActivitySender(ActivityQueue queue, Producer<String, String> producer, String topic, JsonMapper json,
            MeterRegistry meters) {
        this.queue = queue;
        this.producer = producer;
        this.topic = topic;
        this.json = json;
        this.meters = meters;
    }

    @Override
    public void start() {
        if (running.compareAndSet(false, true)) {
            Thread sender = new Thread(this::run, THREAD_NAME);
            sender.setDaemon(true);
            thread = sender;
            sender.start();
        }
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        Thread sender = thread;
        try {
            if (sender != null) {
                sender.join(DRAIN.plus(CLOSE).toMillis());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    /** Starts before the web server takes requests and stops after it has finished with them. */
    @Override
    public int getPhase() {
        return PHASE;
    }

    private void run() {
        try {
            while (running.get()) {
                ActivityRecord record = queue.poll(POLL);
                if (record != null) {
                    send(record);
                }
            }
            drain();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            producer.close(CLOSE);
        }
    }

    /** What is queued when the service stops goes out, for at most five seconds. */
    private void drain() throws InterruptedException {
        long deadline = System.nanoTime() + DRAIN.toNanos();
        ActivityRecord record;
        while (System.nanoTime() < deadline && (record = queue.poll(Duration.ZERO)) != null) {
            send(record);
        }
    }

    private void send(ActivityRecord record) {
        try {
            ProducerRecord<String, String> message = new ProducerRecord<>(topic, null, record.key(),
                    json.writeValueAsString(record));
            header(message, "ce_specversion", "1.0");
            header(message, "ce_id", UUID.randomUUID().toString());
            header(message, "ce_type", "gateway.activity.recorded");
            header(message, "ce_source", "/gateway");
            header(message, "ce_time", record.time().toString());
            header(message, "content-type", "application/json");
            if (record.tenantId() != null) {
                header(message, "tenant-id", record.tenantId());
            }
            producer.send(message, (metadata, error) -> {
                if (error == null) {
                    meters.counter("activity.sent").increment();
                } else {
                    failed(error);
                }
            });
        } catch (RuntimeException e) {
            failed(e);
        }
    }

    private void failed(Exception error) {
        meters.counter("activity.dropped", "reason", "send_failed").increment();
        log.debug("activity record dropped: {}", error.toString());
    }

    private static void header(ProducerRecord<String, String> message, String name, String value) {
        message.headers().add(name, value.getBytes(StandardCharsets.UTF_8));
    }
}

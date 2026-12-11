package com.elioo.gateway.tenant;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Keeps the {@link TenantDirectory} equal to the registry topic. One daemon thread reads the whole topic from
 * the beginning (no consumer group, no committed offsets), marks the directory caught up once it has reached the
 * end offsets it saw at the start, and then follows the topic. It never blocks application start-up: until it
 * has caught up the tenant registry health indicator is out of service, and that is all.
 *
 * <p>Before catch-up a missing topic or broker is retried every second (one WARN at the first failure). After
 * it, a failing poll keeps the copy and the readiness (one WARN at the start of the outage, one INFO at its end).
 */
public final class TenantFeed implements SmartLifecycle {

    private static final Logger LOG = LoggerFactory.getLogger(TenantFeed.class);
    private static final Duration POLL = Duration.ofMillis(500);
    private static final long RETRY_MS = 1000;
    /** How often, after catch-up, the broker is asked a cheap question to notice an outage. */
    private static final Duration CHECK_INTERVAL = Duration.ofSeconds(5);
    /** How long that question may take; wakeup() cuts it short on stop. */
    private static final Duration CHECK_TIMEOUT = Duration.ofSeconds(2);

    private final Duration checkInterval;
    private final TenancyProperties properties;
    private final TenantDirectory directory;
    private final AtomicLong lag = new AtomicLong();
    private final CountDownLatch stopped = new CountDownLatch(1);
    private volatile KafkaConsumer<String, byte[]> consumer;
    private volatile Thread thread;
    private volatile boolean running;

    public TenantFeed(TenancyProperties properties, TenantDirectory directory, MeterRegistry meters) {
        this(properties, directory, meters, CHECK_INTERVAL);
    }

    /** The check interval is injected only so a test need not wait seconds for an outage to be noticed. */
    TenantFeed(TenancyProperties properties, TenantDirectory directory, MeterRegistry meters, Duration checkInterval) {
        this.checkInterval = checkInterval;
        this.properties = properties;
        this.directory = directory;
        Gauge.builder("gateway.tenant.records", directory, TenantDirectory::size).register(meters);
        Gauge.builder("gateway.tenant.feed.lag", lag, AtomicLong::get).register(meters);
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        Thread t = new Thread(this::run, "elioo-tenant-feed");
        t.setDaemon(true);
        thread = t;
        t.start();
    }

    @Override
    public synchronized void stop() {
        if (!running) {
            return;
        }
        running = false;
        stopped.countDown();
        KafkaConsumer<String, byte[]> c = consumer;
        if (c != null) {
            c.wakeup();
        }
        Thread t = thread;
        try {
            t.join(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    static Map<String, Object> settings(TenancyProperties properties) {
        Map<String, Object> settings = new HashMap<>(properties.kafka());
        settings.put("bootstrap.servers", properties.bootstrapServers());
        settings.put("key.deserializer", StringDeserializer.class.getName());
        settings.put("value.deserializer", ByteArrayDeserializer.class.getName());
        settings.put("client.id", "gateway-tenant-feed");
        settings.put("enable.auto.commit", "false");
        settings.put("auto.offset.reset", "earliest");
        settings.put("isolation.level", "read_committed");
        settings.put("allow.auto.create.topics", "false");
        settings.put("default.api.timeout.ms", "5000");
        settings.remove("group.id");
        return settings;
    }

    private void run() {
        boolean warned = false;
        try {
            while (running && !directory.caughtUp()) {
                try {
                    catchUp();
                } catch (WakeupException e) {
                    return;
                } catch (RuntimeException e) {
                    if (!warned) {
                        LOG.warn("tenant registry {} is not readable yet, retrying every second: {}",
                                properties.topic(), e.toString());
                        warned = true;
                    }
                    closeConsumer();
                    pause();
                }
            }
            follow();
        } finally {
            closeConsumer();
        }
    }

    /** Reads from the beginning up to the end offsets seen now; marks the directory caught up when it gets there. */
    private void catchUp() {
        KafkaConsumer<String, byte[]> c = new KafkaConsumer<>(settings(properties));
        consumer = c;
        List<PartitionInfo> infos = c.partitionsFor(properties.topic());
        if (infos == null || infos.isEmpty()) {
            throw new IllegalStateException("topic " + properties.topic() + " has no partitions yet");
        }
        List<TopicPartition> partitions = infos.stream()
                .map(info -> new TopicPartition(info.topic(), info.partition())).toList();
        c.assign(partitions);
        c.seekToBeginning(partitions);
        Map<TopicPartition, Long> ends = c.endOffsets(partitions);
        while (running && !reached(c, ends)) {
            drain(c.poll(POLL));
        }
        if (running) {
            updateLag(c, partitions);
            directory.markCaughtUp();
            LOG.info("tenant registry read: {} tenants", directory.size());
        }
    }

    private static boolean reached(KafkaConsumer<String, byte[]> c, Map<TopicPartition, Long> ends) {
        for (Map.Entry<TopicPartition, Long> end : ends.entrySet()) {
            if (c.position(end.getKey()) < end.getValue()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Follows the topic. {@code poll} does not throw when the broker is unreachable (it returns nothing), so an
     * outage is noticed by asking the broker for the end offsets every {@code checkInterval} (every pass while
     * one is on): a failure starts the outage (one WARN), the next success ends it (one INFO). The copy and the
     * readiness are kept throughout, and the lag gauge keeps its last value.
     */
    private void follow() {
        boolean outage = false;
        long lastCheck = System.nanoTime();
        while (running) {
            try {
                KafkaConsumer<String, byte[]> c = consumer;
                drain(c.poll(POLL));
                if (outage || System.nanoTime() - lastCheck >= checkInterval.toNanos()) {
                    c.endOffsets(c.assignment(), CHECK_TIMEOUT);
                    lastCheck = System.nanoTime();
                    if (outage) {
                        LOG.info("tenant registry {} is readable again", properties.topic());
                        outage = false;
                    }
                }
                updateLag(c, c.assignment());
            } catch (WakeupException e) {
                return;
            } catch (RuntimeException e) {
                lastCheck = System.nanoTime();
                if (!outage) {
                    LOG.warn("tenant registry {} cannot be read, serving the copy held: {}", properties.topic(),
                            e.toString());
                    outage = true;
                }
                pause();
            }
        }
    }

    private void drain(Iterable<ConsumerRecord<String, byte[]>> records) {
        for (ConsumerRecord<String, byte[]> record : records) {
            directory.apply(record.key(), record.value());
        }
    }

    private void updateLag(KafkaConsumer<String, byte[]> c, Set<TopicPartition> partitions) {
        updateLag(c, List.copyOf(partitions));
    }

    private void updateLag(KafkaConsumer<String, byte[]> c, List<TopicPartition> partitions) {
        long total = 0;
        for (TopicPartition partition : partitions) {
            total += c.currentLag(partition).orElse(0);
        }
        lag.set(total);
    }

    private void pause() {
        try {
            stopped.await(RETRY_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void closeConsumer() {
        KafkaConsumer<String, byte[]> c = consumer;
        consumer = null;
        if (c != null) {
            try {
                c.close(Duration.ofSeconds(2));
            } catch (RuntimeException e) {
                LOG.debug("closing the tenant feed consumer failed", e);
            }
        }
    }
}

package com.elioo.appointment.core.tenancy;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.StringDeserializer;

import lombok.extern.slf4j.Slf4j;

/**
 * The directory from {@code platform.tenant.v1} (P51, R2). One platform thread, {@code elioo-tenant-directory},
 * reads the topic with a plain consumer that has no group: it assigns every partition and reads each from its
 * start, so every instance holds the whole directory and no offset is committed. The directory is caught up once
 * every partition's position has reached the end offset read at the start; the thread then polls for ever. A
 * topic that does not exist yet, or a poll that fails, is logged at WARN by class and tried again after a second.
 */
@Slf4j
public final class KafkaTenantSource implements TenantSource {

    /** The name of the reading thread. */
    public static final String THREAD_NAME = "elioo-tenant-directory";

    private static final Duration POLL = Duration.ofMillis(200);
    private static final Duration METADATA = Duration.ofSeconds(2);
    private static final long RETRY_MILLIS = 1000;
    private static final long STOP_WAIT_MILLIS = 10_000;

    private final Map<String, Object> consumerProperties;
    private final String topic;
    private final TenantDirectory directory;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Thread thread;
    private volatile KafkaConsumer<String, String> consumer;

    /**
     * @param consumerProperties the service's consumer settings (brokers, security): the group, the commit and the
     *                           deserializers are set here whatever they say
     * @param topic              {@code platform.tenant.v1}
     */
    public KafkaTenantSource(Map<String, Object> consumerProperties, String topic, TenantDirectory directory) {
        Map<String, Object> properties = new HashMap<>(consumerProperties);
        properties.remove(ConsumerConfig.GROUP_ID_CONFIG);
        properties.remove(ConsumerConfig.GROUP_INSTANCE_ID_CONFIG);
        properties.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        properties.put(ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG, false);
        properties.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        properties.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        this.consumerProperties = Map.copyOf(properties);
        this.topic = topic;
        this.directory = directory;
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        thread = Thread.ofPlatform().name(THREAD_NAME).daemon().start(this::run);
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        KafkaConsumer<String, String> open = consumer;
        if (open != null) {
            open.wakeup();
        }
        Thread reading = thread;
        if (reading != null && reading != Thread.currentThread()) {
            try {
                reading.join(STOP_WAIT_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    private void run() {
        while (running.get()) {
            try (KafkaConsumer<String, String> reader = new KafkaConsumer<>(consumerProperties)) {
                consumer = reader;
                readUntilStopped(reader, awaitPartitions(reader));
            } catch (WakeupException stopped) {
                log.debug("Tenant directory read stopped");
            } catch (RuntimeException e) {
                if (running.get()) {
                    log.warn("Tenant directory read failed, trying again: error={}", e.getClass().getSimpleName());
                    pause();
                }
            } finally {
                consumer = null;
            }
        }
    }

    /** The topic's partitions; while the topic does not exist, one WARN and a second's wait between looks. */
    private List<TopicPartition> awaitPartitions(KafkaConsumer<String, String> reader) {
        List<TopicPartition> partitions = partitionsOf(reader);
        boolean logged = false;
        while (partitions.isEmpty() && running.get()) {
            if (!logged) {
                log.warn("Tenant topic not found yet: topic={}", topic);
                logged = true;
            }
            pause();
            partitions = partitionsOf(reader);
        }
        return partitions;
    }

    private List<TopicPartition> partitionsOf(KafkaConsumer<String, String> reader) {
        try {
            List<PartitionInfo> infos = reader.partitionsFor(topic, METADATA);
            if (infos == null) {
                return List.of();
            }
            return infos.stream().map(info -> new TopicPartition(topic, info.partition())).toList();
        } catch (org.apache.kafka.common.errors.TimeoutException notThereYet) {
            return List.of();
        }
    }

    private void readUntilStopped(KafkaConsumer<String, String> reader, List<TopicPartition> partitions) {
        if (partitions.isEmpty()) {
            return;
        }
        reader.assign(partitions);
        reader.seekToBeginning(partitions);
        Map<TopicPartition, Long> ends = reader.endOffsets(partitions);
        boolean reachedEnd = false;
        while (running.get()) {
            for (ConsumerRecord<String, String> record : reader.poll(POLL)) {
                directory.apply(record.key(), record.value());
            }
            if (!reachedEnd && ends.entrySet().stream().allMatch(end -> reader.position(end.getKey()) >= end.getValue())) {
                reachedEnd = true;
                directory.markCaughtUp();
                log.info("Tenant directory read to the end of the topic: tenants={}", directory.all().size());
            }
        }
    }

    private void pause() {
        try {
            Thread.sleep(RETRY_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            running.set(false);
        }
    }
}

package com.elioo.appointment.integration.messaging;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.config.TopicConfig;
import org.apache.kafka.common.errors.TopicExistsException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.kafka.KafkaContainer;

import com.elioo.appointment.core.messaging.CloudEventHeaders;
import com.elioo.appointment.core.messaging.EventKey;
import com.elioo.appointment.core.security.TenantContext;
import com.elioo.appointment.integration.AbstractIntegrationTest;
import com.elioo.appointment.integration.TestTenancy;

import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryOptions;
import reactor.util.context.Context;

/**
 * Base for the messaging integration tests (GUIDE §16, accepted: P50): the Postgres of
 * {@link AbstractIntegrationTest} plus one Kafka broker for the whole run, started once and shared
 * by every subclass. The broker creates no topic by itself, as the cluster runs (spec §5.7): a test
 * creates its topics with {@link #ensureTopic}. {@code elioo.messaging.enabled} is on.
 *
 * <p>The service's own relay is off ({@code elioo.messaging.relay.enabled=false}): a relay running
 * in this shared context would send and mark the rows other tests write and hold the advisory lock
 * on its own schedule. The relay tests build their relays and run each round themselves; a test
 * class that needs the wired relay turns it back on with its own {@code @TestPropertySource} (a
 * dynamic property here would outrank it).
 *
 * <p>With tenancy (P51) a test reaches its records and outbox rows as the default tenant's ({@code TestTenancy}): it
 * writes in that tenant ({@link #defaultTenant()}), keys its records with {@link #eventKey} and gives them the
 * tenant's header ({@link #withDefaultTenant}); without tenancy each of these is as it always was.
 */
@TestPropertySource(properties = "elioo.messaging.relay.enabled=false")
public abstract class AbstractMessagingIntegrationTest extends AbstractIntegrationTest {

    /** The platform's compose broker image (P50 Versions): one Kafka across tests and compose. */
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.2.2")
            .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false");

    static {
        KAFKA.start();
    }

    /** A data topic's partitions on the cluster (spec §5.7). */
    private static final int PARTITIONS = 6;
    private static final long ADMIN_TIMEOUT_SECONDS = 30;
    private static final Duration POLL = Duration.ofMillis(200);
    private static final Duration PARTITIONS_WAIT = Duration.ofSeconds(10);

    @DynamicPropertySource
    static void configureMessaging(DynamicPropertyRegistry registry) {
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("elioo.messaging.enabled", () -> "true");
    }

    /**
     * For {@code contextWrite} (P51): the default tenant, so a transaction upstream of it is that tenant's. Without
     * tenancy it binds none.
     */
    protected static Context defaultTenant() {
        return TenantContext.with(TestTenancy.defaultTenant().orElse(null));
    }

    /** The record key of {@code id}'s events as the default tenant's change writes it: {@code <tenant>:<id>}, or the id. */
    protected static String eventKey(UUID id) {
        return new EventKey(TestTenancy.defaultTenant().orElse(null), id).value();
    }

    /** {@code record} with the default tenant's {@code tenant-id} header, as its relay sends it; unchanged without tenancy. */
    protected static <V> ProducerRecord<String, V> withDefaultTenant(ProducerRecord<String, V> record) {
        TestTenancy.defaultTenant().ifPresent(tenant ->
                record.headers().add(CloudEventHeaders.TENANT_ID, tenant.getBytes(StandardCharsets.UTF_8)));
        return record;
    }

    /**
     * Connections to the test database outside any pool, for a relay's lock session: the service's pool's own factory,
     * as the kit takes it; with tenancy (P51), where the service's factory routes over a pool per database, one on the
     * container's settings.
     */
    protected static ConnectionFactory unpooled(ConnectionFactory connectionFactory) {
        if (connectionFactory instanceof ConnectionPool pool) {
            return pool.unwrap();
        }
        return ConnectionFactories.get(ConnectionFactoryOptions.builder()
                .option(ConnectionFactoryOptions.DRIVER, "postgresql")
                .option(ConnectionFactoryOptions.HOST, POSTGRES.getHost())
                .option(ConnectionFactoryOptions.PORT, POSTGRES.getMappedPort(5432))
                .option(ConnectionFactoryOptions.DATABASE, POSTGRES.getDatabaseName())
                .option(ConnectionFactoryOptions.USER, POSTGRES.getUsername())
                .option(ConnectionFactoryOptions.PASSWORD, POSTGRES.getPassword())
                .build());
    }

    /**
     * Creates {@code name} with 6 partitions and one replica (the test broker is one node):
     * compacted as a data topic, or deleted after the retention as a domain-event topic. A topic
     * that exists already is left as it is.
     */
    protected static void ensureTopic(String name, boolean compacted) {
        ensureTopic(KAFKA.getBootstrapServers(), name, compacted);
    }

    /** {@link #ensureTopic(String, boolean)} on another broker, a test's own. */
    protected static void ensureTopic(String bootstrapServers, String name, boolean compacted) {
        NewTopic topic = new NewTopic(name, PARTITIONS, (short) 1).configs(Map.of(TopicConfig.CLEANUP_POLICY_CONFIG,
                compacted ? TopicConfig.CLEANUP_POLICY_COMPACT : TopicConfig.CLEANUP_POLICY_DELETE));
        try (AdminClient admin = AdminClient.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG,
                bootstrapServers))) {
            admin.createTopics(List.of(topic)).all().get(ADMIN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            if (!(e.getCause() instanceof TopicExistsException)) {
                throw new IllegalStateException("could not create topic " + name, e);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted creating topic " + name, e);
        } catch (TimeoutException e) {
            throw new IllegalStateException("timed out creating topic " + name, e);
        }
    }

    /**
     * Every record on {@code topic}, read from the start of each partition for {@code wait}: the
     * order holds within a partition. No group joins and no offset is committed.
     */
    protected static List<ConsumerRecord<String, String>> consumeAll(String topic, Duration wait) {
        return consumeAll(KAFKA.getBootstrapServers(), topic, Integer.MAX_VALUE, wait);
    }

    /**
     * The records on {@code topic}, read from the start of each partition until at least
     * {@code expected} have arrived (then one more poll, so a duplicate right behind them shows),
     * or until {@code wait} is over: the order holds within a partition. No group joins and no
     * offset is committed.
     *
     * @throws IllegalStateException the topic has no partitions: it was never created
     */
    protected static List<ConsumerRecord<String, String>> consumeAll(String topic, int expected, Duration wait) {
        return consumeAll(KAFKA.getBootstrapServers(), topic, expected, wait);
    }

    /** {@link #consumeAll(String, int, Duration)} on another broker, a test's own. */
    protected static List<ConsumerRecord<String, String>> consumeAll(String bootstrapServers, String topic,
            int expected, Duration wait) {
        Map<String, Object> config = Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers,
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false,
                ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG, false);
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(config)) {
            List<TopicPartition> partitions = partitionsOf(consumer, topic);
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            List<ConsumerRecord<String, String>> records = new ArrayList<>();
            long deadline = System.nanoTime() + wait.toNanos();
            while (records.size() < expected && System.nanoTime() < deadline) {
                consumer.poll(POLL).forEach(records::add);
            }
            if (records.size() >= expected) {
                consumer.poll(POLL).forEach(records::add);
            }
            return records;
        }
    }

    private static List<TopicPartition> partitionsOf(KafkaConsumer<String, String> consumer, String topic) {
        List<PartitionInfo> partitions;
        try {
            partitions = consumer.partitionsFor(topic, PARTITIONS_WAIT);
        } catch (org.apache.kafka.common.errors.TimeoutException e) {
            partitions = List.of();
        }
        if (partitions == null || partitions.isEmpty()) {
            throw new IllegalStateException("topic " + topic + " has no partitions: create it with ensureTopic first");
        }
        return partitions.stream().map(partition -> new TopicPartition(topic, partition.partition())).toList();
    }
}

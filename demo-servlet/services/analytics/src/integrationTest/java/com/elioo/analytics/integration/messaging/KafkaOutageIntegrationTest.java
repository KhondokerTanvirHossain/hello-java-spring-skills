package com.elioo.analytics.integration.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.kafka.KafkaContainer;

import com.elioo.analytics.core.messaging.ChangeType;
import com.elioo.analytics.core.messaging.MessagingProperties;
import com.elioo.analytics.core.messaging.OutboxMetrics;
import com.elioo.analytics.core.messaging.OutboxRelay;
import com.elioo.analytics.core.messaging.OutboxSender;
import com.elioo.analytics.core.messaging.OutboxStore;
import com.elioo.analytics.core.messaging.OutboxWriter;
import com.elioo.analytics.core.messaging.RelayLock;
import com.elioo.analytics.core.messaging.RoundResult;
import com.elioo.analytics.core.messaging.TraceContextCodec;
import com.elioo.analytics.core.util.Ids;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link OutboxRelay} on the servlet stack through a Kafka outage (P50, spec §5.3, §8 "Kafka
 * down"): requests still commit, rounds mark nothing and count their failures, and once Kafka is
 * back every row is sent in order. A round ends within about 6 s while the producer knows no
 * metadata ({@code max.block.ms}), and within 35 s once it does ({@code delivery.timeout.ms} and a
 * margin). The broker here is the test's own, paused and unpaused through Docker, so no other test
 * loses its Kafka. The reactive stack's test of the same name asks the same questions and expects
 * the same answers.
 */
@DisplayName("OutboxRelay through a Kafka outage, on the servlet stack")
@DisabledIf(value = "com.elioo.analytics.integration.TestTenancy#servesTenants",
        disabledReason = "With tenancy the outbox is platform.outbox_event, written in a tenant transaction only (R9);"
                + " TenantMessagingIntegrationTest.eachDatabasesRelayRidesOutAKafkaOutage covers the tenant path")
class KafkaOutageIntegrationTest extends AbstractMessagingIntegrationTest {

    /** The same image as every other Kafka here (P50 Versions), a broker of its own. */
    private static final KafkaContainer OUTAGE_KAFKA = new KafkaContainer("apache/kafka:4.2.2")
            .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false");

    private static final String OUTBOX = SCHEMA + ".outbox_event";
    private static final String TOPIC = "analytics.outage.v1";
    private static final String WARM_TOPIC = "analytics.outage-warm.v1";
    /** Not the service's own lock id, nor another relay test's. */
    private static final long LOCK_ID = 5_005_070L;
    /** A producer that knows no metadata: {@code max.block.ms} (5 s) and a second for the round's own work. */
    private static final Duration COLD_ROUND_LIMIT = Duration.ofSeconds(6);
    /** A producer that knows the topic: {@code delivery.timeout.ms} (30 s) and a margin. */
    private static final Duration WARM_ROUND_LIMIT = Duration.ofSeconds(35);
    private static final Duration RECOVERY = Duration.ofSeconds(120);
    private static final Duration WAIT = Duration.ofSeconds(20);
    private static final JsonMapper JSON = new JsonMapper();

    @Autowired
    private OutboxWriter writer;

    @Autowired
    private TransactionTemplate transaction;

    @Autowired
    private ProducerFactory<String, String> producerFactory;

    @Autowired
    private TraceContextCodec traceContextCodec;

    @Value("${spring.datasource.url}")
    private String jdbcUrl;

    @Value("${spring.datasource.username}")
    private String jdbcUser;

    @Value("${spring.datasource.password}")
    private String jdbcPassword;

    /** A topic's public view in miniature. */
    record Probe(String label) { }

    @BeforeAll
    static void startBroker() {
        OUTAGE_KAFKA.start();
        ensureTopic(OUTAGE_KAFKA.getBootstrapServers(), TOPIC, true);
        ensureTopic(OUTAGE_KAFKA.getBootstrapServers(), WARM_TOPIC, true);
    }

    @AfterAll
    static void stopBroker() {
        OUTAGE_KAFKA.stop();
    }

    private static void pause() {
        OUTAGE_KAFKA.getDockerClient().pauseContainerCmd(OUTAGE_KAFKA.getContainerId()).exec();
    }

    private static void unpause() {
        OUTAGE_KAFKA.getDockerClient().unpauseContainerCmd(OUTAGE_KAFKA.getContainerId()).exec();
    }

    private long unpublished() {
        return jdbcClient.sql("SELECT count(*) FROM " + OUTBOX + " WHERE published_at IS NULL")
                .query(Long.class).single();
    }

    /** A fresh producer with the kit's settings, pointed at this test's broker: it knows no topic yet. */
    private DefaultKafkaProducerFactory<String, String> outageProducer() {
        return (DefaultKafkaProducerFactory<String, String>)
                ((DefaultKafkaProducerFactory<String, String>) producerFactory).copyWithConfigurationOverride(
                        Map.of(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, OUTAGE_KAFKA.getBootstrapServers()));
    }

    private OutboxRelay relay(DefaultKafkaProducerFactory<String, String> producer, SimpleMeterRegistry meters)
            throws SQLException {
        MessagingProperties properties = new MessagingProperties(true, OUTBOX, new MessagingProperties.Relay(
                true, Duration.ofMillis(200), 500, LOCK_ID, Duration.ofDays(7), Duration.ofHours(1)), null);
        return new OutboxRelay(
                new OutboxStore(jdbcClient, transaction, OUTBOX, Clock.systemUTC()),
                new RelayLock(new SimpleDriverDataSource(DriverManager.getDriver(jdbcUrl), jdbcUrl, jdbcUser, jdbcPassword),
                        LOCK_ID, "analytics-outbox-relay-lock-outage"),
                new OutboxSender(new KafkaTemplate<>(producer), traceContextCodec),
                new OutboxMetrics(meters, Clock.systemUTC()), properties, Clock.systemUTC());
    }

    private void write(String topic, UUID key, long version) {
        transaction.executeWithoutResult(status -> writer.write(topic, key,
                version == 1 ? ChangeType.CREATED : ChangeType.UPDATED, version, new Probe("v" + version)));
    }

    private RoundResult round(OutboxRelay relay) {
        return relay.round();
    }

    private void housekeeping(OutboxRelay relay) {
        relay.housekeeping();
    }

    private static void stop(OutboxRelay relay) {
        relay.stop();
    }

    /** Runs rounds until nothing waits, Kafka being back. */
    private void drain(OutboxRelay relay) {
        long deadline = System.nanoTime() + RECOVERY.toNanos();
        while (unpublished() > 0) {
            assertThat(System.nanoTime()).as("every row sent within %s of Kafka's return", RECOVERY)
                    .isLessThan(deadline);
            round(relay);
        }
    }

    /** The versions of {@code key}'s records, in the order the topic holds them. */
    private static List<Long> versionsOf(List<ConsumerRecord<String, String>> records, UUID key) {
        return records.stream().filter(record -> record.key().equals(key.toString()))
                .map(record -> JSON.readTree(record.value()).path("version").asLong()).toList();
    }

    /** One round, timed. */
    private RoundResult timedRound(OutboxRelay relay, Duration limit, int round) {
        long start = System.nanoTime();
        RoundResult result = round(relay);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).as("round %d's duration", round).isLessThan(limit);
        return result;
    }

    @Test
    @DisplayName("Kafka down, the producer knowing no metadata: writes commit, rounds end within 6 s and mark nothing, failures count; Kafka back: all sent in order")
    void kafkaDownThenUp() throws SQLException {
        DefaultKafkaProducerFactory<String, String> producer = outageProducer();
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        OutboxRelay relay = relay(producer, meters);
        UUID key = Ids.newId();
        try {
            pause();
            try {
                for (long version = 1; version <= 5; version++) {
                    write(TOPIC, key, version);
                }
                assertThat(unpublished()).as("writes commit while Kafka is down").isEqualTo(5);

                for (int round = 0; round < 3; round++) {
                    assertThat(timedRound(relay, COLD_ROUND_LIMIT, round)).isEqualTo(new RoundResult(true, 5, 0, true));
                }
                assertThat(meters.get("elioo.outbox.send.failures").counter().count()).isEqualTo(3.0);
                assertThat(unpublished()).as("nothing marked").isEqualTo(5);
            } finally {
                unpause();
            }

            drain(relay);

            List<ConsumerRecord<String, String>> records = consumeAll(OUTAGE_KAFKA.getBootstrapServers(), TOPIC, 5, WAIT);
            assertThat(versionsOf(records, key)).containsExactly(1L, 2L, 3L, 4L, 5L);
            housekeeping(relay);
            assertThat(meters.get("elioo.outbox.backlog").gauge().value()).isZero();
        } finally {
            stop(relay);
            producer.destroy();
        }
    }

    @Test
    @DisplayName("Kafka down, the producer already knowing the topic: a round ends within 35 s, marks nothing, counts the failure; Kafka back: all sent in order")
    void kafkaDownThenUpWithAWarmProducer() throws SQLException {
        DefaultKafkaProducerFactory<String, String> producer = outageProducer();
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        OutboxRelay relay = relay(producer, meters);
        UUID warmUp = Ids.newId();
        UUID key = Ids.newId();
        try {
            write(WARM_TOPIC, warmUp, 1);
            assertThat(round(relay)).as("the producer learns the topic").isEqualTo(new RoundResult(true, 1, 1, false));
            pause();
            try {
                for (long version = 1; version <= 5; version++) {
                    write(WARM_TOPIC, key, version);
                }

                // The sends queue at once and expire after delivery.timeout.ms; the round waits for all of them.
                assertThat(timedRound(relay, WARM_ROUND_LIMIT, 0)).isEqualTo(new RoundResult(true, 5, 0, true));
                assertThat(meters.get("elioo.outbox.send.failures").counter().count()).isEqualTo(1.0);
                assertThat(unpublished()).as("nothing marked").isEqualTo(5);
            } finally {
                unpause();
            }

            drain(relay);

            List<ConsumerRecord<String, String>> records =
                    consumeAll(OUTAGE_KAFKA.getBootstrapServers(), WARM_TOPIC, 6, WAIT);
            // A send that timed out on the client may still have reached the broker before the resend:
            // the key's last run is what a consumer ends on, and it is in order.
            assertThat(versionsOf(records, key)).endsWith(1L, 2L, 3L, 4L, 5L);
            housekeeping(relay);
            assertThat(meters.get("elioo.outbox.backlog").gauge().value()).isZero();
        } finally {
            stop(relay);
            producer.destroy();
        }
    }
}

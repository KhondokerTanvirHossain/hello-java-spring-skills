package {{root}}.integration.messaging;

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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.kafka.KafkaContainer;

import {{root}}.core.messaging.ChangeType;
import {{root}}.core.messaging.MessagingProperties;
import {{root}}.core.messaging.OutboxMetrics;
import {{root}}.core.messaging.OutboxRelay;
import {{root}}.core.messaging.OutboxSender;
import {{root}}.core.messaging.OutboxStore;
import {{root}}.core.messaging.OutboxWriter;
import {{root}}.core.messaging.RelayLock;
import {{root}}.core.messaging.RoundResult;
import {{root}}.core.messaging.TraceContextCodec;
import {{root}}.core.util.Ids;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link OutboxRelay} on the servlet stack through a Kafka outage (P50, spec §5.3, §8 "Kafka
 * down"): requests still commit, every round ends within the producer's {@code max.block.ms} and
 * marks nothing, the failures are counted, and once Kafka is back every row is sent in order. The
 * broker here is the test's own, paused and unpaused through Docker, so no other test loses its
 * Kafka. The reactive stack's test of the same name asks the same questions and expects the same
 * answers.
 */
@DisplayName("OutboxRelay through a Kafka outage, on the servlet stack")
class KafkaOutageIntegrationTest extends AbstractMessagingIntegrationTest {

    /** The same image as every other Kafka here (P50 Versions), a broker of its own. */
    private static final KafkaContainer OUTAGE_KAFKA = new KafkaContainer("apache/kafka:4.2.2")
            .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false");

    private static final String OUTBOX = SCHEMA + ".outbox_event";
    private static final String TOPIC = "{{service}}.outage.v1";
    /** Not the service's own lock id, nor another relay test's. */
    private static final long LOCK_ID = 5_005_070L;
    /** {@code max.block.ms} (5 s) and a second for the lock, the read and the round's own work. */
    private static final Duration ROUND_LIMIT = Duration.ofSeconds(6);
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

    @Test
    @DisplayName("Kafka down: writes commit, rounds end within 6 s and mark nothing, failures count; Kafka back: all sent in order")
    void kafkaDownThenUp() throws SQLException {
        // The kit's producer settings, pointed at this test's broker; a fresh producer, so it knows no topic yet.
        DefaultKafkaProducerFactory<String, String> outageFactory = (DefaultKafkaProducerFactory<String, String>)
                ((DefaultKafkaProducerFactory<String, String>) producerFactory).copyWithConfigurationOverride(
                        Map.of(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, OUTAGE_KAFKA.getBootstrapServers()));
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        MessagingProperties properties = new MessagingProperties(true, OUTBOX, new MessagingProperties.Relay(
                true, Duration.ofMillis(200), 500, LOCK_ID, Duration.ofDays(7), Duration.ofHours(1)), null);
        OutboxRelay relay = new OutboxRelay(
                new OutboxStore(jdbcClient, transaction, OUTBOX, Clock.systemUTC()),
                new RelayLock(new SimpleDriverDataSource(DriverManager.getDriver(jdbcUrl), jdbcUrl, jdbcUser, jdbcPassword),
                        LOCK_ID, "{{service}}-outbox-relay-lock-outage"),
                new OutboxSender(new KafkaTemplate<>(outageFactory), traceContextCodec),
                new OutboxMetrics(meters), properties, Clock.systemUTC());
        UUID key = Ids.newId();
        try {
            pause();
            try {
                for (long version = 1; version <= 5; version++) {
                    long v = version;
                    transaction.executeWithoutResult(status -> writer.write(TOPIC, key,
                            v == 1 ? ChangeType.CREATED : ChangeType.UPDATED, v, new Probe("v" + v)));
                }
                assertThat(unpublished()).as("writes commit while Kafka is down").isEqualTo(5);

                for (int round = 0; round < 3; round++) {
                    long start = System.nanoTime();
                    RoundResult result = relay.round();
                    Duration took = Duration.ofNanos(System.nanoTime() - start);

                    assertThat(took).as("round %d's duration", round).isLessThan(ROUND_LIMIT);
                    assertThat(result).isEqualTo(new RoundResult(true, 5, 0, true));
                }
                assertThat(meters.get("elioo.outbox.send.failures").counter().count()).isEqualTo(3.0);
                assertThat(unpublished()).as("nothing marked").isEqualTo(5);
            } finally {
                unpause();
            }

            long deadline = System.nanoTime() + RECOVERY.toNanos();
            while (unpublished() > 0) {
                assertThat(System.nanoTime()).as("every row sent within %s of Kafka's return", RECOVERY)
                        .isLessThan(deadline);
                relay.round();
            }

            List<ConsumerRecord<String, String>> records =
                    consumeAll(OUTAGE_KAFKA.getBootstrapServers(), TOPIC, 5, WAIT);
            assertThat(records).extracting(record -> JSON.readTree(record.value()).path("version").asLong())
                    .containsExactly(1L, 2L, 3L, 4L, 5L);
            relay.housekeeping();
            assertThat(meters.get("elioo.outbox.backlog").gauge().value()).isZero();
        } finally {
            relay.stop();
            outageFactory.destroy();
        }
    }
}

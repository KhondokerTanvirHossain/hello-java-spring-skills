package {{root}}.integration.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.kafka.support.SendResult;

import {{root}}.core.messaging.ChangeType;
import {{root}}.core.messaging.CloudEventHeaders;
import {{root}}.core.messaging.InvalidEventException;
import {{root}}.core.messaging.TopicName;
import {{root}}.core.util.Ids;
import {{root}}.integration.LogLines;
import {{root}}.integration.messaging.ProbeViewListener.Recorder;
import com.github.dockerjava.api.DockerClient;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A listener's failures on the servlet stack against real Postgres and Kafka (P50, spec §5.4),
 * through {@link ProbeViewListener} and the kit's error handler: a record that cannot be applied
 * (unreadable, breaking the contract, refused by a constraint) is tried 3 times, then goes to
 * {@code <service>.dlt.<topic>} on its partition with its error class and without the exception's
 * message or stack trace, and the partition moves on; a database that is down pauses the partition
 * and retries in place until the record is applied, never dead-lettering it. The reactive stack's
 * test of the same name asks the same questions and expects the same answers.
 */
@DisplayName("Listener errors on the servlet stack")
@Import(ProbeViewListener.Wiring.class)
@ExtendWith(OutputCaptureExtension.class)
class ListenerErrorsIntegrationTest extends AbstractMessagingIntegrationTest {

    private static final String TOPIC = ProbeViewListener.TOPIC;
    private static final Duration WAIT = Duration.ofSeconds(30);
    /** The outage test's wait: the back-off may have grown to 8 s by the time the database is back. */
    private static final Duration RECOVERY_WAIT = Duration.ofSeconds(60);
    private static final long SEND_SECONDS = 10;
    /** How long a read of the whole dead-letter topic polls: its records are there already. */
    private static final Duration READ = Duration.ofSeconds(5);
    /** How long the database is away. */
    private static final Duration OUTAGE = Duration.ofSeconds(8);
    /**
     * How long into the outage the record is sent. Hikari hands out a connection used within the last
     * 500 ms without checking it, and this test's own set-up has just used one: such a connection
     * would carry the statement into the paused server, where it waits with no bound (the limitation
     * P50 accepts). Sent later, the listener's connection is checked and the outage surfaces.
     */
    private static final Duration BEFORE_SEND = Duration.ofSeconds(1);
    private static final long SAMPLE_MILLIS = 50;
    private static final JsonMapper JSON = new JsonMapper();

    @Autowired
    private ProbeViewListener listener;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    private MeterRegistry meterRegistry;

    @Value("${spring.application.name}")
    private String service;

    private Recorder recorder;
    private String deadLetterTopic;

    /** A row of the view, as the tests compare it. */
    record ViewRow(String label, long sourceVersion, boolean deleted) { }

    @BeforeEach
    void createViewAndDeadLetterTopic() {
        jdbcClient.sql(ProbeViewListener.CREATE_TABLE).update();
        recorder = listener.recorder();
        deadLetterTopic = TopicName.deadLetter(service, TOPIC);
        ensureTopic(deadLetterTopic, false);
    }

    /** Every test waits for its own records, so no write is in flight when the table goes. */
    @AfterEach
    void dropView() {
        jdbcClient.sql(ProbeViewListener.DROP_TABLE).update();
    }

    /** An event's value as the relay sends it. */
    private static String event(UUID id, long version, ChangeType change, String label) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", id.toString());
        value.put("version", version);
        value.put("change", change.value());
        value.put("occurredAt", Instant.now().toString());
        value.put("data", Map.of("label", label));
        return JSON.writeValueAsString(value);
    }

    /** Sends {@code value} under {@code id} with an event id, to {@code partition} or, when null, the key's. */
    private SendResult<String, String> send(Integer partition, UUID id, UUID eventId, String value) {
        ProducerRecord<String, String> record = withDefaultTenant(
                new ProducerRecord<>(TOPIC, partition, eventKey(id), value));
        record.headers().add(CloudEventHeaders.ID, eventId.toString().getBytes(StandardCharsets.UTF_8));
        return kafkaTemplate.send(record).orTimeout(SEND_SECONDS, TimeUnit.SECONDS).join();
    }

    private SendResult<String, String> send(UUID id, String value) {
        return send(null, id, Ids.newId(), value);
    }

    /** Waits until the listener has committed {@code writes} writes of {@code id}. */
    private void awaitApplied(UUID id, int writes, Duration wait) {
        await().atMost(wait).until(() -> recorder.appliedFor(id).size() >= writes);
    }

    /**
     * Sends a good record right behind {@code sent}, on its partition, and waits until it is applied:
     * the partition has moved past {@code sent}.
     */
    private void nextOnThePartitionIsApplied(SendResult<String, String> sent) {
        UUID next = Ids.newId();
        send(sent.getRecordMetadata().partition(), next, Ids.newId(), event(next, 1, ChangeType.CREATED, "next"));
        awaitApplied(next, 1, WAIT);
        assertThat(row(next)).contains(new ViewRow("next", 1, false));
    }

    private Optional<ViewRow> row(UUID id) {
        return jdbcClient.sql("SELECT label, source_version, deleted FROM " + ProbeViewListener.TABLE
                        + " WHERE id = :id")
                .param("id", id)
                .query((rs, rowNum) -> new ViewRow(rs.getString("label"), rs.getLong("source_version"),
                        rs.getBoolean("deleted")))
                .optional();
    }

    /** The dead letters of {@code id}'s records. */
    private List<ConsumerRecord<String, String>> deadLettersOf(UUID id) {
        return consumeAll(deadLetterTopic, READ).stream().filter(record -> eventKey(id).equals(record.key())).toList();
    }

    private static String header(ConsumerRecord<String, String> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    private double counter(String name, String tag, String value) {
        Counter counter = meterRegistry.find(name).tag(tag, value).counter();
        return counter == null ? 0 : counter.count();
    }

    private double pausedPartitions() {
        Gauge gauge = meterRegistry.find("elioo.messaging.paused.partitions").gauge();
        assertThat(gauge).as("elioo.messaging.paused.partitions is registered").isNotNull();
        return gauge.value();
    }

    /** {@code id}'s record was handed to the listener exactly 3 times, each time at {@code sent}'s offset. */
    private void calledThreeTimes(UUID id, SendResult<String, String> sent) {
        assertThat(recorder.callsFor(id)).hasSize(3).allSatisfy(call -> {
            assertThat(call.partition()).isEqualTo(sent.getRecordMetadata().partition());
            assertThat(call.offset()).isEqualTo(sent.getRecordMetadata().offset());
        });
    }

    /** One dead letter of {@code id}: same value, same partition, the error class, no message, no stack trace. */
    private ConsumerRecord<String, String> deadLetter(UUID id, SendResult<String, String> sent) {
        List<ConsumerRecord<String, String>> letters = deadLettersOf(id);
        assertThat(letters).as("dead letters of %s", id).hasSize(1);
        ConsumerRecord<String, String> letter = letters.getFirst();
        assertThat(letter.partition()).isEqualTo(sent.getRecordMetadata().partition());
        assertThat(letter.value()).isEqualTo(sent.getProducerRecord().value());
        assertThat(letter.headers().lastHeader(KafkaHeaders.DLT_EXCEPTION_MESSAGE)).isNull();
        assertThat(letter.headers().lastHeader(KafkaHeaders.DLT_EXCEPTION_STACKTRACE)).isNull();
        assertThat(letter.headers().lastHeader(KafkaHeaders.DLT_KEY_EXCEPTION_MESSAGE)).isNull();
        assertThat(letter.headers().lastHeader(KafkaHeaders.DLT_KEY_EXCEPTION_STACKTRACE)).isNull();
        return letter;
    }

    @Test
    @DisplayName("a record that is not JSON is tried 3 times, then goes to the dead-letter topic on its partition, with its error class only")
    void poisonRecordReachesTheDeadLetterTopicAfterThreeAttempts() {
        UUID id = Ids.newId();
        SendResult<String, String> sent = send(id, "{not json");

        nextOnThePartitionIsApplied(sent);

        calledThreeTimes(id, sent);
        ConsumerRecord<String, String> letter = deadLetter(id, sent);
        assertThat(header(letter, KafkaHeaders.DLT_EXCEPTION_FQCN)).isEqualTo(InvalidEventException.class.getName());
        assertThat(header(letter, KafkaHeaders.DLT_ORIGINAL_TOPIC)).isEqualTo(TOPIC);
        assertThat(row(id)).isEmpty();
    }

    @Test
    @DisplayName("JSON without a version breaks the contract: it is dead-lettered")
    void contractViolationIsPoison() {
        UUID id = Ids.newId();
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", id.toString());
        value.put("change", ChangeType.CREATED.value());
        value.put("occurredAt", Instant.now().toString());
        value.put("data", Map.of("label", "one"));
        SendResult<String, String> sent = send(id, JSON.writeValueAsString(value));

        nextOnThePartitionIsApplied(sent);

        calledThreeTimes(id, sent);
        assertThat(header(deadLetter(id, sent), KafkaHeaders.DLT_EXCEPTION_FQCN))
                .isEqualTo(InvalidEventException.class.getName());
        assertThat(row(id)).isEmpty();
    }

    @Test
    @DisplayName("a write a constraint refuses is poison, not an outage: 3 attempts, the dead-letter topic, and the partition moves on")
    void constraintViolationIsPoisonNotTransient(CapturedOutput output) throws ClassNotFoundException {
        double transientBefore = counter("elioo.messaging.retries", "kind", "transient");
        double poisonBefore = counter("elioo.messaging.retries", "kind", "poison");
        UUID id = Ids.newId();
        SendResult<String, String> sent = send(id, event(id, 1, ChangeType.CREATED, "forbidden"));

        nextOnThePartitionIsApplied(sent);

        calledThreeTimes(id, sent);
        String errorClass = header(deadLetter(id, sent), KafkaHeaders.DLT_EXCEPTION_FQCN);
        assertThat(DataIntegrityViolationException.class.isAssignableFrom(Class.forName(errorClass)))
                .as("%s is a DataIntegrityViolationException", errorClass).isTrue();
        assertThat(counter("elioo.messaging.retries", "kind", "transient")).isEqualTo(transientBefore);
        assertThat(counter("elioo.messaging.retries", "kind", "poison")).isEqualTo(poisonBefore + 2);
        assertThat(row(id)).isEmpty();
        // P17: a constraint violation is logged by the constraint's name; the driver's text quotes the row.
        assertThat(output.getOut()).doesNotContain("Failing row").doesNotContain("forbidden");
        assertThat(LogLines.json(output))
                .filteredOn(line -> line.path("message").asString().contains("key=" + eventKey(id))
                        && "ERROR".equals(line.path("level").asString()))
                .singleElement()
                .satisfies(line -> assertThat(line.path("message").asString())
                        .contains("constraint=probe_view_label_check"));
    }

    @Test
    @DisplayName("with the database down the partition pauses and the record is retried in place until it is applied, never dead-lettered")
    void databaseDownPausesAndRecovers(CapturedOutput output) throws InterruptedException {
        double transientBefore = counter("elioo.messaging.retries", "kind", "transient");
        UUID id = Ids.newId();
        DockerClient docker = POSTGRES.getDockerClient();
        double mostPaused = 0;

        docker.pauseContainerCmd(POSTGRES.getContainerId()).exec();
        try {
            long outageEnds = System.nanoTime() + OUTAGE.toNanos();
            Thread.sleep(BEFORE_SEND.toMillis());
            send(id, event(id, 1, ChangeType.CREATED, "one"));
            while (System.nanoTime() < outageEnds) {
                mostPaused = Math.max(mostPaused, pausedPartitions());
                Thread.sleep(SAMPLE_MILLIS);
            }
        } finally {
            docker.unpauseContainerCmd(POSTGRES.getContainerId()).exec();
        }

        awaitApplied(id, 1, RECOVERY_WAIT);
        assertThat(row(id)).contains(new ViewRow("one", 1, false));
        assertThat(mostPaused).as("paused partitions during the outage").isGreaterThanOrEqualTo(1);
        assertThat(counter("elioo.messaging.retries", "kind", "transient")).isGreaterThan(transientBefore);
        assertThat(recorder.callsFor(id)).hasSizeGreaterThanOrEqualTo(2);
        assertThat(deadLettersOf(id)).isEmpty();
        assertThat(LogLines.json(output)).as("one WARN for the record when it starts pausing")
                .filteredOn(line -> "WARN".equals(line.path("level").asString())
                        && line.path("message").asString().contains("key=" + eventKey(id)))
                .hasSize(1);
    }

    @Test
    @DisplayName("a dead letter counts on elioo.messaging.dead.letters and logs one ERROR line naming the record, never its value")
    void deadLetterCounterCounts(CapturedOutput output) {
        double before = counter("elioo.messaging.dead.letters", "topic", TOPIC);
        UUID id = Ids.newId();
        UUID eventId = Ids.newId();
        String marker = "payload-" + Ids.newId();
        SendResult<String, String> sent = send(null, id, eventId, "{\"" + marker + "\": ");

        await().atMost(WAIT).until(() -> counter("elioo.messaging.dead.letters", "topic", TOPIC) >= before + 1);

        assertThat(counter("elioo.messaging.dead.letters", "topic", TOPIC)).isEqualTo(before + 1);
        List<JsonNode> errors = LogLines.json(output).stream()
                .filter(line -> "ERROR".equals(line.path("level").asString())
                        && line.path("message").asString().contains("eventId=" + eventId))
                .toList();
        assertThat(errors).hasSize(1);
        assertThat(errors.getFirst().path("message").asString()).contains(
                "topic=" + TOPIC,
                "partition=" + sent.getRecordMetadata().partition(),
                "offset=" + sent.getRecordMetadata().offset(),
                "key=" + eventKey(id),
                "error=InvalidEventException");
        assertThat(output.getOut()).doesNotContain(marker);
    }
}

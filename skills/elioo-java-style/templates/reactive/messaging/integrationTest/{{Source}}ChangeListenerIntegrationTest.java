package {{root}}.integration.{{feature}};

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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.kafka.support.SendResult;

import {{root}}.core.messaging.ChangeType;
import {{root}}.core.messaging.CloudEventHeaders;
import {{root}}.core.messaging.InvalidEventException;
import {{root}}.core.messaging.TopicName;
import {{root}}.core.util.Ids;
import {{root}}.integration.messaging.AbstractMessagingIntegrationTest;
import {{root}}.{{feature}}.adapter.in.messaging.{{Source}}ChangeListener;

import tools.jackson.databind.json.JsonMapper;

/**
 * {@link {{Source}}ChangeListener} keeps {{schema}}.{{source_table}}_view a copy of {@value #TOPIC}
 * against real Postgres and Kafka (GUIDE §16, accepted: P50): a newer event is applied, an older one
 * changes nothing, {@code DELETED} marks the row and the tombstone removes it, and an event the
 * listener cannot read goes to the dead-letter topic. Every check reads the table or a topic: the
 * service's group may have other members in this run, and any of them writes the same table.
 */
@DisplayName("{{Source}}ChangeListener against real Postgres and Kafka")
@Import({{Source}}ChangeListenerIntegrationTest.TopicsFirst.class)
class {{Source}}ChangeListenerIntegrationTest extends AbstractMessagingIntegrationTest {

    private static final String TOPIC = {{Source}}ChangeListener.TOPIC;
    private static final UUID OWNER_ID = UUID.fromString("00000000-0000-7000-8000-000000000001");
    private static final Duration WAIT = Duration.ofSeconds(60);
    private static final long SEND_SECONDS = 10;
    private static final JsonMapper JSON = new JsonMapper();

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    private Topics topics;

    /** A row of the copy, as the tests compare it. */
    record ViewRow(UUID {{ownerCamel}}Id, String type, long sourceVersion, boolean deleted) { }

    /** The topic the listener reads and its dead-letter topic. */
    record Topics(String source, String deadLetter) { }

    /** Creates both topics before the listener's container subscribes (the cluster creates none by itself). */
    @TestConfiguration(proxyBeanMethods = false)
    static class TopicsFirst {

        @Bean
        Topics {{sourceCamel}}Topics(@Value("${spring.application.name}") String service) {
            Topics topics = new Topics(TOPIC, TopicName.deadLetter(service, TOPIC));
            ensureTopic(topics.source(), true);
            ensureTopic(topics.deadLetter(), false);
            return topics;
        }
    }

    /** An event's value as the owner's relay sends it; {@code type} is ignored on {@code DELETED}. */
    private static String event(UUID id, long version, ChangeType change, String type) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("{{sourceCamel}}Id", id.toString());
        data.put("{{ownerCamel}}Id", OWNER_ID.toString());
        data.put("type", type);
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", id.toString());
        value.put("version", version);
        value.put("change", change.value());
        value.put("occurredAt", Instant.parse("2026-11-21T08:00:00Z").toString());
        value.put("data", change.isDeleted() ? null : data);
        return JSON.writeValueAsString(value);
    }

    /**
     * Sends {@code value} under {@code key} with an event id, to {@code partition} or, when null, the key's; with
     * tenancy (P51) with the default tenant's {@code tenant-id} header, as the owner's relay sends it.
     */
    private SendResult<String, String> send(Integer partition, String key, String value) {
        ProducerRecord<String, String> record = withDefaultTenant(new ProducerRecord<>(TOPIC, partition, key, value));
        record.headers().add(CloudEventHeaders.ID, Ids.newId().toString().getBytes(StandardCharsets.UTF_8));
        return kafkaTemplate.send(record).orTimeout(SEND_SECONDS, TimeUnit.SECONDS).join();
    }

    private SendResult<String, String> send(UUID id, long version, ChangeType change, String type) {
        return send(null, eventKey(id), event(id, version, change, type));
    }

    private Optional<ViewRow> row(UUID id) {
        return databaseClient.sql("""
                        SELECT {{owner_table}}_id, type, source_version, deleted
                        FROM {{schema}}.{{source_table}}_view WHERE id = :id
                        """)
                .bind("id", id)
                .map(row -> new ViewRow(row.get("{{owner_table}}_id", UUID.class), row.get("type", String.class),
                        row.get("source_version", Long.class), row.get("deleted", Boolean.class)))
                .one().blockOptional();
    }

    private void awaitRow(UUID id, ViewRow expected) {
        await().atMost(WAIT).untilAsserted(() -> assertThat(row(id)).contains(expected));
    }

    /**
     * Sends a good event of another id right behind {@code sent}, on its partition, and waits until it
     * is applied: a partition's records are applied in order, so {@code sent} has been handled.
     */
    private void awaitPartitionPast(SendResult<String, String> sent) {
        UUID next = Ids.newId();
        send(sent.getRecordMetadata().partition(), eventKey(next), event(next, 1, ChangeType.CREATED, "NEXT"));
        awaitRow(next, new ViewRow(OWNER_ID, "NEXT", 1, false));
    }

    private static String header(ConsumerRecord<String, String> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("an event newer than the copy is applied")
    void appliesNewer() {
        UUID id = Ids.newId();
        send(id, 1, ChangeType.CREATED, "EXAMPLE");
        awaitRow(id, new ViewRow(OWNER_ID, "EXAMPLE", 1, false));

        send(id, 2, ChangeType.UPDATED, "CHANGED");

        awaitRow(id, new ViewRow(OWNER_ID, "CHANGED", 2, false));
    }

    @Test
    @DisplayName("an event older than the copy changes nothing")
    void ignoresOlder() {
        UUID id = Ids.newId();
        send(id, 3, ChangeType.UPDATED, "THREE");
        SendResult<String, String> older = send(id, 2, ChangeType.UPDATED, "TWO");

        awaitPartitionPast(older);
        assertThat(row(id)).contains(new ViewRow(OWNER_ID, "THREE", 3, false));
    }

    @Test
    @DisplayName("DELETED marks the copy deleted and clears its data; the tombstone then removes it")
    void deletedThenTombstoneRemovesTheRow() {
        UUID id = Ids.newId();
        send(id, 1, ChangeType.CREATED, "EXAMPLE");
        awaitRow(id, new ViewRow(OWNER_ID, "EXAMPLE", 1, false));

        send(id, 2, ChangeType.DELETED, null);
        awaitRow(id, new ViewRow(null, null, 2, true));

        send(null, eventKey(id), null);
        await().atMost(WAIT).untilAsserted(() -> assertThat(row(id)).isEmpty());
    }

    @Test
    @DisplayName("an event that is not JSON goes to the dead-letter topic with its error class, and the partition moves on")
    void malformedGoesToDeadLetter() {
        UUID id = Ids.newId();
        SendResult<String, String> sent = send(null, eventKey(id), "not json");

        awaitPartitionPast(sent);
        List<ConsumerRecord<String, String>> letters = consumeAll(topics.deadLetter(), Integer.MAX_VALUE,
                Duration.ofSeconds(5)).stream().filter(letter -> eventKey(id).equals(letter.key())).toList();
        assertThat(letters).isNotEmpty().allSatisfy(letter -> {
            assertThat(letter.value()).isEqualTo("not json");
            assertThat(letter.partition()).isEqualTo(sent.getRecordMetadata().partition());
            assertThat(header(letter, KafkaHeaders.DLT_EXCEPTION_FQCN)).isEqualTo(InvalidEventException.class.getName());
            assertThat(letter.headers().lastHeader(KafkaHeaders.DLT_EXCEPTION_MESSAGE)).isNull();
            assertThat(letter.headers().lastHeader(KafkaHeaders.DLT_EXCEPTION_STACKTRACE)).isNull();
        });
        assertThat(row(id)).isEmpty();
    }
}

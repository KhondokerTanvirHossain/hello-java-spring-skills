package com.elioo.reporting.integration.appointment;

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

import com.elioo.reporting.appointment.adapter.in.messaging.AppointmentChangeListener;
import com.elioo.reporting.core.messaging.ChangeType;
import com.elioo.reporting.core.messaging.CloudEventHeaders;
import com.elioo.reporting.core.messaging.InvalidEventException;
import com.elioo.reporting.core.messaging.TopicName;
import com.elioo.reporting.core.util.Ids;
import com.elioo.reporting.integration.messaging.AbstractMessagingIntegrationTest;
import com.elioo.reporting.integration.security.TestJwts;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link AppointmentChangeListener} keeps reporting.appointment_view a copy of {@value #TOPIC} against
 * real Postgres and Kafka (GUIDE §16, accepted: P50), and the daily counts follow it: a requested and
 * then confirmed appointment counts once, a cancelled one no longer counts, an older event changes
 * nothing, {@code DELETED} marks the row and the tombstone removes it, and an event the listener cannot
 * read goes to {@code reporting.dlt.appointment.appointment.v1}. Events are sent as appointment's relay
 * sends them, with a test template. Every check reads the table, the report or a topic.
 */
@DisplayName("AppointmentChangeListener against real Postgres and Kafka")
@Import(AppointmentChangeListenerIntegrationTest.TopicsFirst.class)
class AppointmentChangeListenerIntegrationTest extends AbstractMessagingIntegrationTest {

    private static final String TOPIC = AppointmentChangeListener.TOPIC;
    private static final String DEAD_LETTER_TOPIC = "reporting.dlt.appointment.appointment.v1";
    private static final String REPORT_URI = "/api/v1/reporting/admin/appointments/daily-counts";
    private static final UUID PATIENT_ID = UUID.fromString("00000000-0000-7000-8000-000000000001");
    private static final Instant STARTS_AT = Instant.parse("2026-12-03T09:30:00Z");
    private static final String DAY = "2026-12-03";
    private static final Duration WAIT = Duration.ofSeconds(60);
    private static final long SEND_SECONDS = 10;
    private static final JsonMapper JSON = new JsonMapper();

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    private Topics topics;

    /** A row of the copy, as the tests compare it. */
    record ViewRow(UUID doctorId, String status, long sourceVersion, boolean deleted) { }

    /** The topic the listener reads and its dead-letter topic. */
    record Topics(String source, String deadLetter) { }

    /** Creates both topics before the listener's container subscribes (the cluster creates none by itself). */
    @TestConfiguration(proxyBeanMethods = false)
    static class TopicsFirst {

        @Bean
        Topics appointmentTopics(@Value("${spring.application.name}") String service) {
            Topics topics = new Topics(TOPIC, TopicName.deadLetter(service, TOPIC));
            ensureTopic(topics.source(), true);
            ensureTopic(topics.deadLetter(), false);
            return topics;
        }
    }

    /** An event's value as appointment's relay sends it; the data is left out on {@code DELETED}. */
    private static String event(UUID id, long version, ChangeType change, UUID doctorId, String status) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("appointmentId", id.toString());
        data.put("doctorId", doctorId.toString());
        data.put("patientId", PATIENT_ID.toString());
        data.put("startsAt", STARTS_AT.toString());
        data.put("status", status);
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", id.toString());
        value.put("version", version);
        value.put("change", change.value());
        value.put("occurredAt", Instant.parse("2026-11-30T08:00:00Z").toString());
        value.put("data", change.isDeleted() ? null : data);
        return JSON.writeValueAsString(value);
    }

    /** Sends {@code value} under {@code key} with an event id, to {@code partition} or, when null, the key's. */
    private SendResult<String, String> send(Integer partition, String key, String value) {
        ProducerRecord<String, String> record = new ProducerRecord<>(TOPIC, partition, key, value);
        record.headers().add(CloudEventHeaders.ID, Ids.newId().toString().getBytes(StandardCharsets.UTF_8));
        return kafkaTemplate.send(record).orTimeout(SEND_SECONDS, TimeUnit.SECONDS).join();
    }

    private SendResult<String, String> send(UUID id, long version, ChangeType change, UUID doctorId, String status) {
        return send(null, id.toString(), event(id, version, change, doctorId, status));
    }

    private Optional<ViewRow> row(UUID id) {
        return databaseClient.sql("""
                        SELECT doctor_id, status, source_version, deleted
                        FROM reporting.appointment_view WHERE id = :id
                        """)
                .bind("id", id)
                .map(row -> new ViewRow(row.get("doctor_id", UUID.class), row.get("status", String.class),
                        row.get("source_version", Long.class), row.get("deleted", Boolean.class)))
                .one().blockOptional();
    }

    private void awaitRow(UUID id, ViewRow expected) {
        await().atMost(WAIT).untilAsserted(() -> assertThat(row(id)).contains(expected));
    }

    /** The report's count for {@code doctorId} on {@link #DAY}, through the API as an admin; 0 when it has no line. */
    private long countOf(UUID doctorId) {
        byte[] body = webTestClient.get().uri(REPORT_URI + "?from=" + DAY + "&to=" + DAY)
                .headers(headers -> headers.setBearerAuth(TestJwts.token("admin-a", "ADMIN")))
                .exchange()
                .expectStatus().isOk()
                .expectBody().returnResult().getResponseBody();
        long count = 0;
        for (JsonNode line : JSON.readTree(body).get("data")) {
            if (doctorId.toString().equals(line.get("doctorId").asString())) {
                count += line.get("count").asLong();
            }
        }
        return count;
    }

    /**
     * Sends a good event of another id right behind {@code sent}, on its partition, and waits until it
     * is applied: a partition's records are applied in order, so {@code sent} has been handled.
     */
    private void awaitPartitionPast(SendResult<String, String> sent) {
        UUID next = Ids.newId();
        UUID doctorId = Ids.newId();
        send(sent.getRecordMetadata().partition(), next.toString(),
                event(next, 1, ChangeType.CREATED, doctorId, "REQUESTED"));
        awaitRow(next, new ViewRow(doctorId, "REQUESTED", 1, false));
    }

    private static String header(ConsumerRecord<String, String> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("a requested appointment counts, and still counts once confirmed")
    void requestedCountsConfirmedCounts() {
        UUID id = Ids.newId();
        UUID doctorId = Ids.newId();

        send(id, 1, ChangeType.CREATED, doctorId, "REQUESTED");
        awaitRow(id, new ViewRow(doctorId, "REQUESTED", 1, false));
        assertThat(countOf(doctorId)).isEqualTo(1);

        send(id, 2, ChangeType.of("CONFIRMED"), doctorId, "CONFIRMED");
        awaitRow(id, new ViewRow(doctorId, "CONFIRMED", 2, false));
        assertThat(countOf(doctorId)).isEqualTo(1);
    }

    @Test
    @DisplayName("a cancelled appointment leaves the count")
    void cancelledLeavesTheCount() {
        UUID id = Ids.newId();
        UUID doctorId = Ids.newId();
        send(id, 1, ChangeType.CREATED, doctorId, "REQUESTED");
        awaitRow(id, new ViewRow(doctorId, "REQUESTED", 1, false));
        assertThat(countOf(doctorId)).isEqualTo(1);

        send(id, 2, ChangeType.of("CANCELLED"), doctorId, "CANCELLED");

        awaitRow(id, new ViewRow(doctorId, "CANCELLED", 2, false));
        assertThat(countOf(doctorId)).isZero();
    }

    @Test
    @DisplayName("an event older than the copy changes nothing")
    void olderEventIgnored() {
        UUID id = Ids.newId();
        UUID doctorId = Ids.newId();
        send(id, 3, ChangeType.of("CONFIRMED"), doctorId, "CONFIRMED");
        SendResult<String, String> older = send(id, 2, ChangeType.of("CANCELLED"), doctorId, "CANCELLED");

        awaitPartitionPast(older);
        assertThat(row(id)).contains(new ViewRow(doctorId, "CONFIRMED", 3, false));
        assertThat(countOf(doctorId)).isEqualTo(1);
    }

    @Test
    @DisplayName("DELETED marks the copy deleted, clears its data and leaves the count; the tombstone then removes it")
    void deletedThenTombstone() {
        UUID id = Ids.newId();
        UUID doctorId = Ids.newId();
        send(id, 1, ChangeType.CREATED, doctorId, "REQUESTED");
        awaitRow(id, new ViewRow(doctorId, "REQUESTED", 1, false));

        send(id, 2, ChangeType.DELETED, doctorId, null);
        awaitRow(id, new ViewRow(null, null, 2, true));
        assertThat(countOf(doctorId)).isZero();

        send(null, id.toString(), null);
        await().atMost(WAIT).untilAsserted(() -> assertThat(row(id)).isEmpty());
    }

    @Test
    @DisplayName("an event that is not JSON goes to reporting.dlt.appointment.appointment.v1 with its error class, and the partition moves on")
    void malformedGoesToReportingDltAppointment() {
        assertThat(topics.deadLetter()).isEqualTo(DEAD_LETTER_TOPIC);
        UUID id = Ids.newId();
        SendResult<String, String> sent = send(null, id.toString(), "not json");

        awaitPartitionPast(sent);
        List<ConsumerRecord<String, String>> letters = consumeAll(DEAD_LETTER_TOPIC, Integer.MAX_VALUE,
                Duration.ofSeconds(5)).stream().filter(letter -> id.toString().equals(letter.key())).toList();
        assertThat(letters).hasSize(1).allSatisfy(letter -> {
            assertThat(letter.value()).isEqualTo("not json");
            assertThat(letter.partition()).isEqualTo(sent.getRecordMetadata().partition());
            assertThat(header(letter, KafkaHeaders.DLT_EXCEPTION_FQCN)).isEqualTo(InvalidEventException.class.getName());
            assertThat(letter.headers().lastHeader(KafkaHeaders.DLT_EXCEPTION_MESSAGE)).isNull();
            assertThat(letter.headers().lastHeader(KafkaHeaders.DLT_EXCEPTION_STACKTRACE)).isNull();
        });
        assertThat(row(id)).isEmpty();
    }
}

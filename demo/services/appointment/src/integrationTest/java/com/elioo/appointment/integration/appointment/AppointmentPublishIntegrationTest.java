package com.elioo.appointment.integration.appointment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

import com.elioo.appointment.integration.ApiSteps;
import com.elioo.appointment.integration.messaging.AbstractMessagingIntegrationTest;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A requested appointment reaches Kafka end to end (GUIDE §16, accepted: P50): the use case writes
 * its event to the outbox, and the service's own relay, switched on here, sends it to
 * {@code appointment.appointment.v1}. The context is closed after the class, so its relay never
 * sends what other test classes write.
 */
@DisplayName("Appointment events on Kafka, against real Postgres and Kafka")
@TestPropertySource(properties = "elioo.messaging.relay.enabled=true")
@DirtiesContext
class AppointmentPublishIntegrationTest extends AbstractMessagingIntegrationTest {

    private static final String TOPIC = "appointment.appointment.v1";
    private static final Duration WAIT = Duration.ofSeconds(30);

    @Autowired
    private JsonMapper jsonMapper;

    @BeforeAll
    static void createTopic() {
        ensureTopic(TOPIC, true);
        // The service audits: its audit rows share the outbox, and the relay sends them to their own topic.
        ensureTopic("appointment.audit.v1", false);
    }

    private long unpublished() {
        return databaseClient.sql("SELECT count(*) AS n FROM appointment.outbox_event WHERE published_at IS NULL")
                .map(row -> row.get("n", Long.class))
                .one().block();
    }

    private static String header(ConsumerRecord<String, String> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("a request yields one CREATED record keyed by the id, with the five public fields and no reason")
    void requestIsPublished() {
        ApiSteps steps = new ApiSteps(webTestClient);
        String patientId = steps.registerPatient("patient-a");
        String doctorId = steps.registerDoctor("doctor-a", "Cardiology");

        String id = steps.requestAppointment("patient-a", doctorId);

        await().atMost(WAIT).until(() -> unpublished() == 0);
        List<ConsumerRecord<String, String>> records = consumeAll(TOPIC, 1, WAIT).stream()
                .filter(record -> id.equals(record.key()))
                .toList();
        assertThat(records).hasSize(1);
        ConsumerRecord<String, String> record = records.getFirst();
        assertThat(header(record, "ce_type")).isEqualTo("appointment.appointment.CREATED");
        assertThat(header(record, "ce_source")).isEqualTo("/appointment");

        JsonNode event = jsonMapper.readTree(record.value());
        assertThat(event.get("id").asString()).isEqualTo(id);
        assertThat(event.get("version").asLong()).isEqualTo(1L);
        assertThat(event.get("change").asString()).isEqualTo("CREATED");
        JsonNode data = event.get("data");
        assertThat(data.propertyNames())
                .containsExactlyInAnyOrder("appointmentId", "doctorId", "patientId", "startsAt", "status");
        assertThat(data.get("appointmentId").asString()).isEqualTo(id);
        assertThat(data.get("doctorId").asString()).isEqualTo(doctorId);
        assertThat(data.get("patientId").asString()).isEqualTo(patientId);
        assertThat(data.get("status").asString()).isEqualTo("REQUESTED");
        assertThat(record.value()).doesNotContain("Follow-up");
    }
}

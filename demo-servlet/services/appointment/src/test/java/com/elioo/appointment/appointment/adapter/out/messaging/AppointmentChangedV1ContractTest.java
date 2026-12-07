package com.elioo.appointment.appointment.adapter.out.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import com.elioo.appointment.appointment.domain.Appointment;
import com.elioo.appointment.core.messaging.ChangeType;
import com.elioo.appointment.core.messaging.EventEnvelope;
import com.elioo.appointment.core.messaging.OutboxEventFactory;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The topic's contract (GUIDE §16, accepted: P50): {@code contracts/appointment.appointment.v1.json}
 * is the event as consumers see it, checked in. The producer writes exactly it, and a consumer
 * reads it back, with the mapper the service runs with (Boot's, from its auto-configuration). A
 * change that fails here is a new topic version ({@code v2}), published alongside {@code v1};
 * adding an optional field is not one.
 */
@DisplayName("AppointmentChangedV1 contract")
class AppointmentChangedV1ContractTest {

    private static final String EXAMPLE = "/contracts/appointment.appointment.v1.json";
    private static final String TOPIC = "appointment.appointment.v1";
    private static final UUID ID = UUID.fromString("00000000-0000-7000-8000-0000000000aa");
    private static final UUID PATIENT_ID = UUID.fromString("00000000-0000-7000-8000-000000000001");
    private static final UUID DOCTOR_ID = UUID.fromString("00000000-0000-7000-8000-000000000002");
    private static final Instant STARTS_AT = Instant.parse("2026-12-03T09:30:00Z");
    private static final Instant OCCURRED_AT = Instant.parse("2026-11-30T08:00:00Z");
    private static final AppointmentChangedV1 VIEW =
            new AppointmentChangedV1(ID, DOCTOR_ID, PATIENT_ID, STARTS_AT, "REQUESTED");

    /** Boot's JsonMapper, built as the running service builds it. */
    private final ApplicationContextRunner boot = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class));

    private static String example() {
        try (InputStream in = AppointmentChangedV1ContractTest.class.getResourceAsStream(EXAMPLE)) {
            assertThat(in).as("checked-in example " + EXAMPLE).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    @DisplayName("the producer writes the checked-in example")
    void writesTheCheckedInExample() {
        boot.run(context -> {
            JsonMapper mapper = context.getBean(JsonMapper.class);
            OutboxEventFactory events = new OutboxEventFactory(mapper, Clock.fixed(OCCURRED_AT, ZoneOffset.UTC),
                    "appointment", Map::of);

            String payload = events.eventsFor(TOPIC, ID, ChangeType.CREATED, 1, VIEW).getFirst().payload();

            assertThat(mapper.readTree(payload)).isEqualTo(mapper.readTree(example()));
        });
    }

    @Test
    @DisplayName("a consumer reads the checked-in example, and an added optional field breaks nothing")
    void consumerReadsTheCheckedInExample() {
        boot.run(context -> {
            JsonMapper mapper = context.getBean(JsonMapper.class);

            EventEnvelope<AppointmentChangedV1> event = EventEnvelope.read(mapper, example(), AppointmentChangedV1.class);

            assertThat(event.id()).isEqualTo(ID);
            assertThat(event.version()).isEqualTo(1L);
            assertThat(event.change()).isEqualTo("CREATED");
            assertThat(event.occurredAt()).isEqualTo(OCCURRED_AT);
            assertThat(event.data()).isEqualTo(VIEW);

            ObjectNode added = (ObjectNode) mapper.readTree(example());
            ((ObjectNode) added.get("data")).put("addedLater", "an optional field a newer producer sends");
            EventEnvelope<AppointmentChangedV1> newer = EventEnvelope.read(mapper, mapper.writeValueAsString(added),
                    AppointmentChangedV1.class);

            assertThat(newer.data()).isEqualTo(VIEW);
        });
    }

    @Test
    @DisplayName("of(…) carries only the public fields, never the reason")
    void ofCarriesThePublicFields() {
        Appointment appointment = Appointment.request(PATIENT_ID, DOCTOR_ID, STARTS_AT, "checkup", OCCURRED_AT);

        AppointmentChangedV1 view = AppointmentChangedV1.of(appointment);

        assertThat(view).isEqualTo(
                new AppointmentChangedV1(appointment.getId(), DOCTOR_ID, PATIENT_ID, STARTS_AT, "REQUESTED"));
        assertThat(view.toString()).doesNotContain("checkup");
    }
}

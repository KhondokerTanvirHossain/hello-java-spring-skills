package com.elioo.reporting.appointment.adapter.in.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import com.elioo.reporting.appointment.adapter.in.messaging.dto.AppointmentChangedV1;
import com.elioo.reporting.core.messaging.EventEnvelope;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * This service's side of {@code appointment.appointment.v1}'s contract (GUIDE §16, accepted: P50): it
 * reads the owner's checked-in example, {@code services/appointment/src/test/resources/contracts/}
 * (copied onto this test classpath by the build), into its own copy of the record, with the mapper
 * the service runs with. A field appointment renames or retypes fails here; one it adds does not.
 */
@DisplayName("AppointmentChangedV1 contract, as reporting reads it")
class AppointmentChangedV1ContractTest {

    private static final String EXAMPLE = "/contracts/appointment.appointment.v1.json";
    private static final UUID ID = UUID.fromString("00000000-0000-7000-8000-0000000000aa");
    private static final UUID PATIENT_ID = UUID.fromString("00000000-0000-7000-8000-000000000001");
    private static final UUID DOCTOR_ID = UUID.fromString("00000000-0000-7000-8000-000000000002");
    private static final AppointmentChangedV1 VIEW = new AppointmentChangedV1(ID, DOCTOR_ID, PATIENT_ID,
            Instant.parse("2026-12-03T09:30:00Z"), "REQUESTED");

    /** Boot's JsonMapper, built as the running service builds it. */
    private final ApplicationContextRunner boot = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class));

    private static String example() {
        try (InputStream in = AppointmentChangedV1ContractTest.class.getResourceAsStream(EXAMPLE)) {
            assertThat(in).as("the owner's example " + EXAMPLE).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    @DisplayName("reads the owner's checked-in example into this service's copy of the record")
    void readsTheOwnersExample() {
        boot.run(context -> {
            JsonMapper mapper = context.getBean(JsonMapper.class);

            EventEnvelope<AppointmentChangedV1> event = EventEnvelope.read(mapper, example(), AppointmentChangedV1.class);

            assertThat(event.id()).isEqualTo(ID);
            assertThat(event.version()).isEqualTo(1L);
            assertThat(event.change()).isEqualTo("CREATED");
            assertThat(event.data()).isEqualTo(VIEW);
        });
    }

    @Test
    @DisplayName("a field the owner adds later is ignored")
    void ignoresAnAddedField() {
        boot.run(context -> {
            JsonMapper mapper = context.getBean(JsonMapper.class);
            ObjectNode added = (ObjectNode) mapper.readTree(example());
            ((ObjectNode) added.get("data")).put("addedLater", "an optional field a newer producer sends");

            EventEnvelope<AppointmentChangedV1> event = EventEnvelope.read(mapper, mapper.writeValueAsString(added),
                    AppointmentChangedV1.class);

            assertThat(event.data()).isEqualTo(VIEW);
        });
    }
}

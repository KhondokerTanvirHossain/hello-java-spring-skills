package com.elioo.appointment.core.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Topic names (spec §5.1, §5.4): {@code <service>.<entity>.v<n>} and the consumer's dead-letter topic. */
@DisplayName("TopicName")
class TopicNameTest {

    @Test
    @DisplayName("patient.patient.v1 is service patient, entity patient, version 1")
    void parsesServiceEntityVersion() {
        TopicName topic = TopicName.parse("patient.patient.v1");

        assertThat(topic.service()).isEqualTo("patient");
        assertThat(topic.entity()).isEqualTo("patient");
        assertThat(topic.version()).isEqualTo(1);
        assertThat(topic.value()).isEqualTo("patient.patient.v1");
    }

    @Test
    @DisplayName("v0, uppercase, a missing part or null is refused")
    void refusesV0AndUppercase() {
        assertThatThrownBy(() -> TopicName.parse("patient.patient.v0")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TopicName.parse("Patient.patient.v1")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TopicName.parse("patient.v1")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TopicName.parse(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("the dead-letter topic is <consumer>.dlt.<source>")
    void deadLetterName() {
        assertThat(TopicName.deadLetter("reporting", "appointment.appointment.v1"))
                .isEqualTo("reporting.dlt.appointment.appointment.v1");
    }

    @Test
    @DisplayName("the source topic is read back from a dead-letter topic; anything else is refused")
    void sourceOfDeadLetterInverts() {
        String deadLetter = TopicName.deadLetter("reporting", "appointment.appointment.v1");

        assertThat(TopicName.sourceOfDeadLetter(deadLetter)).isEqualTo("appointment.appointment.v1");
        assertThatThrownBy(() -> TopicName.sourceOfDeadLetter("appointment.appointment.v1"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

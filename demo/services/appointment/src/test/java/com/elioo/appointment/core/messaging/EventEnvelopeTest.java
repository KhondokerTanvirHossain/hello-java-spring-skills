package com.elioo.appointment.core.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

/** Reading an event's value (spec §5.1): a bad event is InvalidEventException, and its reason never holds a value. */
@DisplayName("EventEnvelope")
class EventEnvelopeTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String ID = "8d2c4f1e-0000-7000-8000-000000000001";

    /** A topic's public view, as a consumer declares it. */
    record PatientChangedV1(String givenName, String familyName, LocalDate dateOfBirth) { }

    private static String event(String change, String data) {
        return "{\"id\":\"" + ID + "\",\"version\":7,\"change\":\"" + change + "\","
                + "\"occurredAt\":\"2026-12-04T09:12:44.120Z\",\"data\":" + data + "}";
    }

    @Test
    @DisplayName("reads the spec's example event")
    void readsTheSpecExample() {
        String json = event("UPDATED", "{\"givenName\":\"Ada\",\"familyName\":\"Lovelace\",\"dateOfBirth\":\"1815-12-10\"}");

        EventEnvelope<PatientChangedV1> envelope = EventEnvelope.read(MAPPER, json, PatientChangedV1.class);

        assertThat(envelope.id()).isEqualTo(UUID.fromString(ID));
        assertThat(envelope.version()).isEqualTo(7);
        assertThat(envelope.change()).isEqualTo("UPDATED");
        assertThat(envelope.occurredAt()).isEqualTo(Instant.parse("2026-12-04T09:12:44.120Z"));
        assertThat(envelope.data()).isEqualTo(new PatientChangedV1("Ada", "Lovelace", LocalDate.of(1815, 12, 10)));
    }

    @Test
    @DisplayName("JSON that cannot be read is an InvalidEventException")
    void unreadableJsonIsInvalidEvent() {
        assertThatThrownBy(() -> EventEnvelope.read(MAPPER, "{\"id\":", PatientChangedV1.class))
                .isInstanceOf(InvalidEventException.class);
        assertThatThrownBy(() -> EventEnvelope.read(MAPPER, "[1, 2]", PatientChangedV1.class))
                .isInstanceOf(InvalidEventException.class);
        assertThatThrownBy(() -> EventEnvelope.read(MAPPER, null, PatientChangedV1.class))
                .isInstanceOf(InvalidEventException.class);
    }

    @Test
    @DisplayName("a missing or non-positive version is an InvalidEventException naming version")
    void missingVersionIsInvalidEvent() {
        String noVersion = event("UPDATED", "null").replace("\"version\":7,", "");
        String zero = event("UPDATED", "{}").replace("\"version\":7", "\"version\":0");

        assertThatThrownBy(() -> EventEnvelope.read(MAPPER, noVersion, PatientChangedV1.class))
                .isInstanceOf(InvalidEventException.class)
                .hasMessageContaining("version");
        assertThatThrownBy(() -> EventEnvelope.read(MAPPER, zero, PatientChangedV1.class))
                .isInstanceOf(InvalidEventException.class)
                .hasMessageContaining("version");
    }

    @Test
    @DisplayName("data may be null only on DELETED")
    void nullDataAllowedOnlyOnDeleted() {
        EventEnvelope<PatientChangedV1> deleted = EventEnvelope.read(MAPPER, event("DELETED", "null"), PatientChangedV1.class);

        assertThat(deleted.data()).isNull();
        assertThat(deleted.change()).isEqualTo("DELETED");
        assertThatThrownBy(() -> EventEnvelope.read(MAPPER, event("UPDATED", "null"), PatientChangedV1.class))
                .isInstanceOf(InvalidEventException.class)
                .hasMessageContaining("data");
        String noData = event("CANCELLED", "null").replace(",\"data\":null", "");
        assertThatThrownBy(() -> EventEnvelope.read(MAPPER, noData, PatientChangedV1.class))
                .isInstanceOf(InvalidEventException.class)
                .hasMessageContaining("data");
    }

    @Test
    @DisplayName("an InvalidEventException names the field, never a value from the event")
    void invalidEventMessageCarriesNoPayloadValue() {
        String badId = event("UPDATED", "{}").replace(ID, "secret-name");
        String badData = event("UPDATED", "{\"givenName\":\"Ada\",\"dateOfBirth\":\"secret-name\"}");
        String truncated = "{\"data\":{\"givenName\":\"secret-name\"";
        String badChange = event("secret-name", "{}");

        for (String json : new String[] {badId, badData, truncated, badChange}) {
            assertThatThrownBy(() -> EventEnvelope.read(MAPPER, json, PatientChangedV1.class))
                    .isInstanceOf(InvalidEventException.class)
                    .satisfies(e -> assertThat(e.toString()).doesNotContain("secret-name"))
                    .hasNoCause();
        }
    }
}

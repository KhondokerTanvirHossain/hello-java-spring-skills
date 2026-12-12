package com.elioo.appointment.core.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The outbox rows for one change (spec §5.1): the envelope, the CloudEvents headers and the trace context. */
@DisplayName("OutboxEventFactory")
class OutboxEventFactoryTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-04T09:12:44.120Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final UUID KEY = UUID.fromString("8d2c4f1e-0000-7000-8000-000000000001");
    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
    private static final String TOPIC = "patient.patient.v1";

    /** The topic's public view. */
    record PatientChangedV1(String givenName, String familyName) { }

    private static OutboxEventFactory factory(Map<String, String> traceHeaders) {
        return new OutboxEventFactory(MAPPER, CLOCK, "patient", () -> traceHeaders);
    }

    private static OutboxEventFactory factory(Optional<String> tenant) {
        return new OutboxEventFactory(MAPPER, CLOCK, "patient", Map::of, () -> tenant);
    }

    @Test
    @DisplayName("CREATED: one event, the envelope's five fields and the CloudEvents and trace headers")
    void createdHasEnvelopeAndHeaders() {
        List<OutboxEvent> events = factory(Map.of("traceparent", TRACEPARENT, "baggage", "userId=u-1"))
                .eventsFor(TOPIC, KEY, ChangeType.CREATED, 1, new PatientChangedV1("Ada", "Lovelace"));

        assertThat(events).hasSize(1);
        OutboxEvent event = events.getFirst();
        assertThat(event.topic()).isEqualTo(TOPIC);
        assertThat(event.key()).isEqualTo(KEY.toString());

        JsonNode payload = MAPPER.readTree(event.payload());
        assertThat(payload.propertyNames()).containsExactlyInAnyOrder("id", "version", "change", "occurredAt", "data");
        assertThat(payload.get("id").asString()).isEqualTo(KEY.toString());
        assertThat(payload.get("version").asLong()).isEqualTo(1);
        assertThat(payload.get("change").asString()).isEqualTo("CREATED");
        assertThat(payload.get("occurredAt").asString()).isEqualTo("2026-12-04T09:12:44.120Z");
        assertThat(payload.get("data").get("givenName").asString()).isEqualTo("Ada");

        assertThat(event.headers()).containsOnlyKeys("ce_specversion", "ce_id", "ce_type", "ce_source", "ce_time",
                "content-type", "traceparent", "baggage");
        assertThat(event.headers())
                .containsEntry(CloudEventHeaders.SPEC_VERSION, "1.0")
                .containsEntry(CloudEventHeaders.ID, event.id().toString())
                .containsEntry(CloudEventHeaders.TYPE, "patient.patient.CREATED")
                .containsEntry(CloudEventHeaders.SOURCE, "/patient")
                .containsEntry(CloudEventHeaders.TIME, "2026-12-04T09:12:44.120Z")
                .containsEntry(CloudEventHeaders.CONTENT_TYPE, "application/json")
                .containsEntry(CloudEventHeaders.TRACEPARENT, TRACEPARENT)
                .containsEntry(CloudEventHeaders.BAGGAGE, "userId=u-1");
        assertThat(UUID.fromString(event.headers().get("ce_id"))).isEqualTo(event.id());
    }

    @Test
    @DisplayName("DELETED: the DELETED envelope with data null, then the tombstone with the same key")
    void deletedGivesEnvelopeThenTombstone() {
        List<OutboxEvent> events = factory(Map.of())
                .eventsFor(TOPIC, KEY, ChangeType.DELETED, 4, new PatientChangedV1("Ada", "Lovelace"));

        assertThat(events).hasSize(2);
        JsonNode deleted = MAPPER.readTree(events.get(0).payload());
        assertThat(deleted.get("change").asString()).isEqualTo("DELETED");
        assertThat(deleted.get("version").asLong()).isEqualTo(4);
        assertThat(deleted.get("data").isNull()).isTrue();
        assertThat(events.get(0).headers()).containsEntry(CloudEventHeaders.TYPE, "patient.patient.DELETED");

        OutboxEvent tombstone = events.get(1);
        assertThat(tombstone.payload()).isNull();
        assertThat(tombstone.key()).isEqualTo(KEY.toString());
        assertThat(tombstone.topic()).isEqualTo(TOPIC);
        assertThat(tombstone.id()).isNotEqualTo(events.get(0).id());
        assertThat(tombstone.headers()).containsEntry(CloudEventHeaders.ID, tombstone.id().toString());
    }

    @Test
    @DisplayName("no trace context: no traceparent or baggage header")
    void noTraceContextNoTraceHeaders() {
        OutboxEvent event = factory(Map.of())
                .eventsFor(TOPIC, KEY, ChangeType.UPDATED, 2, new PatientChangedV1("Ada", "Lovelace")).getFirst();

        assertThat(event.headers()).doesNotContainKeys(CloudEventHeaders.TRACEPARENT, CloudEventHeaders.BAGGAGE);
        assertThat(new OutboxEventFactory(MAPPER, CLOCK, "patient", () -> null)
                .eventsFor(TOPIC, KEY, ChangeType.UPDATED, 2, new PatientChangedV1("Ada", "Lovelace")).getFirst().headers())
                .doesNotContainKeys(CloudEventHeaders.TRACEPARENT, CloudEventHeaders.BAGGAGE);
    }

    @Test
    @DisplayName("with a tenant (P51): the key is <slug>:<id>, the tenant-id header names it, the event carries it; the tombstone too")
    void tenantStartsTheKeyAndIsAHeader() {
        List<OutboxEvent> events = factory(Optional.of("north-clinic"))
                .eventsFor(TOPIC, KEY, ChangeType.DELETED, 3, null);

        assertThat(events).hasSize(2).allSatisfy(event -> {
            assertThat(event.key()).isEqualTo("north-clinic:" + KEY);
            assertThat(event.tenantId()).isEqualTo("north-clinic");
            assertThat(event.headers()).containsEntry(CloudEventHeaders.TENANT_ID, "north-clinic");
        });
        assertThat(MAPPER.readTree(events.getFirst().payload()).get("id").asString())
                .as("the envelope's id stays the entity's id").isEqualTo(KEY.toString());
    }

    @Test
    @DisplayName("without a tenant: the key is the id, no tenant-id header, no tenant on the event, as before")
    void noTenantKeepsTodaysKey() {
        OutboxEvent event = factory(Optional.empty())
                .eventsFor(TOPIC, KEY, ChangeType.CREATED, 1, new PatientChangedV1("Ada", "Lovelace")).getFirst();

        assertThat(event.key()).isEqualTo(KEY.toString());
        assertThat(event.tenantId()).isNull();
        assertThat(event.headers()).doesNotContainKey(CloudEventHeaders.TENANT_ID);
        assertThat(factory(Map.of()).eventsFor(TOPIC, KEY, ChangeType.CREATED, 1, new PatientChangedV1("Ada", "Lovelace"))
                .getFirst().headers()).doesNotContainKey(CloudEventHeaders.TENANT_ID);
    }
}

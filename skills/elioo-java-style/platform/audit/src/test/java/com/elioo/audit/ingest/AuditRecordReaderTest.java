package com.elioo.audit.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** The ingest's reading rules (GUIDE §17; Review Focus 5) over the kit's own example event. */
@DisplayName("AuditRecordReader")
class AuditRecordReaderTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final AuditRecordReader reader = new AuditRecordReader();

    @Test
    @DisplayName("it reads the spec's example event, every field")
    void readsSpecExample() {
        IncomingAuditEvent event = reader.read(example());

        assertThat(event.auditId()).isEqualTo(UUID.fromString("0193a5b2-7c10-7a3e-9d41-5e8f2c6b1a04"));
        assertThat(event.service()).isEqualTo("prescription");
        assertThat(event.serviceVersion()).isEqualTo("1.4.2");
        assertThat(event.entityType()).isEqualTo("prescription");
        assertThat(event.entityId()).isEqualTo(UUID.fromString("3f9c2d1e-84b7-7c55-a0e3-6b1d9f4a7c28"));
        assertThat(event.subjectId()).isEqualTo(UUID.fromString("77aa90c4-1f2d-7e6b-8c03-d5a4b9e12f67"));
        assertThat(event.action()).isEqualTo("UPDATED");
        assertThat(event.actor()).isEqualTo("8d2c4e6f-1a3b-7c5d-9e7f-0a1b2c3d4e5f");
        assertThat(event.actorType()).isEqualTo("USER");
        assertThat(event.actorRoles()).containsExactly("DOCTOR");
        assertThat(event.occurredAt()).isEqualTo(Instant.parse("2026-12-04T09:12:44.120Z"));
        assertThat(event.traceId()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
        assertThat(event.clientRequestId()).isNull();
        assertThat(event.changes().get("dosage").get("before").stringValue()).isEqualTo("5 mg");
        assertThat(event.changes().get("dosage").get("after").stringValue()).isEqualTo("10 mg");
        assertThat(event.purpose()).isNull();
    }

    @Test
    @DisplayName("an event without an audit id is refused")
    void missingAuditIdRefused() {
        ObjectNode event = exampleNode();
        event.remove("auditId");

        assertThatThrownBy(() -> reader.read(bytes(event)))
                .isInstanceOf(InvalidAuditRecordException.class)
                .hasMessageContaining("auditId");
    }

    @Test
    @DisplayName("every required field is required, the service version too (its column is NOT NULL)")
    void everyRequiredFieldRefusedWhenMissingOrNull() {
        for (String field : List.of("auditId", "service", "serviceVersion", "entityType", "action", "actor",
                "actorType", "occurredAt")) {
            ObjectNode missing = exampleNode();
            missing.remove(field);
            ObjectNode nulled = exampleNode();
            nulled.putNull(field);

            assertThatThrownBy(() -> reader.read(bytes(missing))).as(field + " missing")
                    .isInstanceOf(InvalidAuditRecordException.class).hasMessageContaining(field);
            assertThatThrownBy(() -> reader.read(bytes(nulled))).as(field + " null")
                    .isInstanceOf(InvalidAuditRecordException.class).hasMessageContaining(field);
        }
    }

    @Test
    @DisplayName("a service cannot claim actorType AUDITOR: only the console writes it")
    void serviceCannotClaimAuditor() {
        ObjectNode event = exampleNode();
        event.put("actorType", "AUDITOR");

        assertThatThrownBy(() -> reader.read(bytes(event)))
                .isInstanceOf(InvalidAuditRecordException.class)
                .hasMessageContaining("actorType");
    }

    @Test
    @DisplayName("SYSTEM is an actor type a service may send")
    void systemActorAccepted() {
        ObjectNode event = exampleNode();
        event.put("actorType", "SYSTEM");
        event.putNull("actorRoles");

        IncomingAuditEvent read = reader.read(bytes(event));

        assertThat(read.actorType()).isEqualTo("SYSTEM");
        assertThat(read.actorRoles()).isNull();
    }

    @Test
    @DisplayName("a value that repeats a key is refused, at any depth, so it is quarantined")
    void duplicateKeyIsQuarantined() {
        // Each value alone is valid: only the repetition can refuse it (a reader that kept the last would
        // store an actor the service never sent first).
        String top = "{\"actor\": \"system:other\", " + text(example()).substring(1);
        String nested = text(example()).replace("\"before\": \"5 mg\"", "\"before\": \"5 mg\", \"before\": \"1 mg\"");

        assertThatThrownBy(() -> reader.read(top.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(InvalidAuditRecordException.class);
        assertThatThrownBy(() -> reader.read(nested.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(InvalidAuditRecordException.class);
    }

    @Test
    @DisplayName("an unknown field is ignored: a newer producer's event still reads")
    void unknownFieldIgnored() {
        ObjectNode event = exampleNode();
        event.put("addedLater", "anything");

        assertThat(reader.read(bytes(event)).auditId())
                .isEqualTo(UUID.fromString("0193a5b2-7c10-7a3e-9d41-5e8f2c6b1a04"));
    }

    @Test
    @DisplayName("changes must be an object or null")
    void changesObjectOrNull() {
        ObjectNode nulled = exampleNode();
        nulled.putNull("changes");
        ObjectNode array = exampleNode();
        array.putArray("changes").add(1);

        assertThat(reader.read(bytes(nulled)).changes()).isNull();
        assertThatThrownBy(() -> reader.read(bytes(array)))
                .isInstanceOf(InvalidAuditRecordException.class).hasMessageContaining("changes");
    }

    @Test
    @DisplayName("fractions are read as BigDecimal, so the hash survives the jsonb round trip")
    void fractionsReadAsBigDecimal() {
        String json = text(example()).replace("\"before\": \"5 mg\"", "\"before\": 1.000000000000000000001");

        IncomingAuditEvent event = reader.read(json.getBytes(StandardCharsets.UTF_8));

        assertThat(event.changes().get("dosage").get("before").isBigDecimal()).isTrue();
        assertThat(event.changes().get("dosage").get("before").decimalValue())
                .isEqualTo(new BigDecimal("1.000000000000000000001"));
    }

    @Test
    @DisplayName("a wrong type, a bad UUID or time, invalid UTF-8, trailing data or no value is refused")
    void malformedValuesRefused() {
        ObjectNode numberService = exampleNode();
        numberService.put("service", 7);
        ObjectNode badId = exampleNode();
        badId.put("entityId", "not-a-uuid");
        ObjectNode badTime = exampleNode();
        badTime.put("occurredAt", "yesterday");
        byte[] invalidUtf8 = {'{', '"', 'a', '"', ':', '"', (byte) 0xC3, (byte) 0x28, '"', '}'};
        byte[] trailing = (text(example()) + " {}").getBytes(StandardCharsets.UTF_8);

        for (byte[] value : List.of(bytes(numberService), bytes(badId), bytes(badTime), invalidUtf8, trailing,
                "[]".getBytes(StandardCharsets.UTF_8))) {
            assertThatThrownBy(() -> reader.read(value)).isInstanceOf(InvalidAuditRecordException.class);
        }
        assertThatThrownBy(() -> reader.read(null)).isInstanceOf(InvalidAuditRecordException.class);
    }

    @Test
    @DisplayName("a refusal names the field, never its value")
    void refusalNeverQuotesTheValue() {
        ObjectNode event = exampleNode();
        event.put("entityId", "patient-jane-doe");

        assertThatThrownBy(() -> reader.read(bytes(event)))
                .isInstanceOf(InvalidAuditRecordException.class)
                .hasMessageContaining("entityId")
                .hasMessageNotContaining("jane");
    }

    private static byte[] example() {
        try (InputStream in = AuditRecordReaderTest.class.getResourceAsStream("/contract/audit-event-v1.json")) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ObjectNode exampleNode() {
        return (ObjectNode) JSON.readTree(example());
    }

    private static byte[] bytes(ObjectNode node) {
        return JSON.writeValueAsBytes(node);
    }

    private static String text(byte[] value) {
        return new String(value, StandardCharsets.UTF_8).strip();
    }
}

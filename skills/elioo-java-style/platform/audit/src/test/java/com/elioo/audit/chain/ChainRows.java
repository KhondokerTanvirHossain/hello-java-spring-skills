package com.elioo.audit.chain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Rows for the canonical-form and hash tests. */
final class ChainRows {

    /** Reads a JSON number with a fraction or an exponent as a BigDecimal. */
    static final JsonMapper DECIMALS = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    /** Reads it as a double, Jackson's default. */
    static final JsonMapper DOUBLES = JsonMapper.builder().build();

    private ChainRows() {
    }

    /** The test vector's row (ChainHashTest). {@code ë} is the letter e with diaeresis. */
    static ChainRow vector() {
        return new ChainRow("appointment.audit.v1:0", 1, UUID.fromString("0190f5a2-7b3c-7d4e-8f00-000000000001"),
                "appointment", "1.4.0", "Booking", UUID.fromString("0190f5a2-7b3c-7d4e-8f00-0000000000b1"),
                UUID.fromString("0190f5a2-7b3c-7d4e-8f00-0000000000c1"), "UPDATED", "user-7", "USER",
                List.of("patient", "staff"), Instant.parse("2026-12-06T09:30:15.123456Z"),
                Instant.parse("2026-12-06T09:30:16.000001Z"), "4bf92f3577b34da6a3ce929d0e0e4736", null,
                DECIMALS.readTree("""
                        {"status": {"before": "BOOKED", "after": "CANCELLED"},
                         "fee": {"before": 5.50, "after": 1E+3},
                         "note": {"before": null, "after": "Zoë\\nwaits"}}"""),
                null);
    }

    /** The vector's row with other changes and times. */
    static ChainRow with(JsonNode changes, Instant occurredAt, Instant receivedAt) {
        ChainRow v = vector();
        return new ChainRow(v.stream(), v.seq(), v.auditId(), v.service(), v.serviceVersion(), v.entityType(),
                v.entityId(), v.subjectId(), v.action(), v.actor(), v.actorType(), v.actorRoles(), occurredAt,
                receivedAt, v.traceId(), v.clientRequestId(), changes, v.purpose());
    }

    static ChainRow withChanges(JsonNode changes) {
        ChainRow v = vector();
        return with(changes, v.occurredAt(), v.receivedAt());
    }
}

package com.elioo.audit.ingest;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads one {@code <service>.audit.v1} record's value, the kit's event (spec §5.1), into an
 * {@link IncomingAuditEvent}, or refuses it with {@link InvalidAuditRecordException} (GUIDE §17):
 * <ul>
 *   <li>one JSON object, UTF-8, nothing after it; a key repeated at any depth is refused
 *       ({@code STRICT_DUPLICATE_DETECTION}), so no reader can be made to see a value the first one
 *       did not;</li>
 *   <li>required: {@code auditId}, {@code service}, {@code serviceVersion}, {@code entityType},
 *       {@code action}, {@code actor}, {@code actorType}, {@code occurredAt}; unknown fields are
 *       ignored, so a newer producer's event still reads;</li>
 *   <li>{@code actorType} is {@code USER} or {@code SYSTEM}: {@code AUDITOR} is the console's alone;</li>
 *   <li>{@code changes} is an object or null. Fractions are read as {@code BigDecimal} (big integers
 *       as {@code BigInteger}), so the hash taken now is the hash of what jsonb gives back.</li>
 * </ul>
 * A refusal's message names the field and the rule, never the value, which can be personal data.
 */
public final class AuditRecordReader {

    private static final Set<String> SERVICE_ACTOR_TYPES = Set.of("USER", "SYSTEM");

    private final JsonMapper mapper = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    /**
     * @param value the record's raw value; null (a tombstone) is refused
     * @throws InvalidAuditRecordException the value is not an audit event a service may send
     */
    public IncomingAuditEvent read(byte[] value) {
        if (value == null) {
            throw new InvalidAuditRecordException("the record has no value");
        }
        JsonNode event = parse(value);
        if (!event.isObject()) {
            throw new InvalidAuditRecordException("the value is not a JSON object");
        }
        return new IncomingAuditEvent(uuid(event, "auditId", true), text(event, "service", true),
                text(event, "serviceVersion", true), text(event, "entityType", true), uuid(event, "entityId", false),
                uuid(event, "subjectId", false), text(event, "action", true), text(event, "actor", true),
                actorType(event), roles(event), occurredAt(event), text(event, "traceId", false),
                text(event, "clientRequestId", false), changes(event), text(event, "purpose", false));
    }

    private JsonNode parse(byte[] value) {
        try {
            return mapper.readTree(value);
        } catch (JacksonException e) {
            // Jackson's own message can quote the offending token; only where it failed is kept.
            throw new InvalidAuditRecordException("the value is not one well-formed UTF-8 JSON value without"
                    + " repeated keys (" + e.getClass().getSimpleName() + at(e) + ")");
        }
    }

    private static String at(JacksonException e) {
        return e.getLocation() == null ? ""
                : " at line " + e.getLocation().getLineNr() + ", column " + e.getLocation().getColumnNr();
    }

    /** The field's node, or null when it is absent or JSON null; a required field must be there. */
    private static JsonNode field(JsonNode event, String name, boolean required) {
        JsonNode node = event.get(name);
        if (node == null || node.isNull()) {
            if (required) {
                throw new InvalidAuditRecordException(name + " is required");
            }
            return null;
        }
        return node;
    }

    private static String text(JsonNode event, String name, boolean required) {
        JsonNode node = field(event, name, required);
        if (node == null) {
            return null;
        }
        if (!node.isString()) {
            throw new InvalidAuditRecordException(name + " must be a string");
        }
        if (required && node.stringValue().isBlank()) {
            throw new InvalidAuditRecordException(name + " is required");
        }
        return node.stringValue();
    }

    private static UUID uuid(JsonNode event, String name, boolean required) {
        String text = text(event, name, required);
        if (text == null) {
            return null;
        }
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException e) {
            throw new InvalidAuditRecordException(name + " must be a UUID");
        }
    }

    private static String actorType(JsonNode event) {
        String type = text(event, "actorType", true);
        if (!SERVICE_ACTOR_TYPES.contains(type)) {
            throw new InvalidAuditRecordException("actorType must be USER or SYSTEM; AUDITOR is the console's own");
        }
        return type;
    }

    private static List<String> roles(JsonNode event) {
        JsonNode node = field(event, "actorRoles", false);
        if (node == null) {
            return null;
        }
        if (!node.isArray()) {
            throw new InvalidAuditRecordException("actorRoles must be an array of strings");
        }
        List<String> roles = new ArrayList<>(node.size());
        for (JsonNode role : node.values()) {
            if (!role.isString()) {
                throw new InvalidAuditRecordException("actorRoles must be an array of strings");
            }
            roles.add(role.stringValue());
        }
        return List.copyOf(roles);
    }

    private static Instant occurredAt(JsonNode event) {
        try {
            return Instant.parse(text(event, "occurredAt", true));
        } catch (DateTimeParseException e) {
            throw new InvalidAuditRecordException("occurredAt must be an ISO-8601 instant");
        }
    }

    private static JsonNode changes(JsonNode event) {
        JsonNode node = field(event, "changes", false);
        if (node != null && !node.isObject()) {
            throw new InvalidAuditRecordException("changes must be an object or null");
        }
        return node;
    }
}

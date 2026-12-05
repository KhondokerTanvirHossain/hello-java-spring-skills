package com.elioo.appointment.core.messaging;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.UUID;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * An event's value (spec §5.1), as a consumer reads it.
 *
 * @param id         the entity's id (the record key)
 * @param version    the entity's version after this change, from 1, strictly increasing per entity
 * @param change     {@code CREATED}, {@code UPDATED}, {@code DELETED} or a word the topic documents
 * @param occurredAt when the change happened
 * @param data       the topic's public view; {@code null} only on {@code DELETED}
 * @param <T>        the public view's record, one per topic version ({@code PatientChangedV1})
 */
public record EventEnvelope<T>(UUID id, long version, String change, Instant occurredAt, T data) {

    /**
     * Reads an event's value. A field the view's record does not declare is the mapper's choice
     * (Boot's ignores it, so an added optional field breaks no consumer).
     *
     * @throws InvalidEventException on unreadable JSON, a missing {@code id}, {@code version},
     *         {@code change} or {@code occurredAt}, a version below 1, or null data on a change
     *         other than {@code DELETED}. Its reason names the field, never a value, and it has no
     *         cause: a parser's message quotes the input.
     */
    public static <T> EventEnvelope<T> read(JsonMapper mapper, String json, Class<T> dataType) {
        if (json == null) {
            throw new InvalidEventException("value is missing");
        }
        JsonNode root;
        try {
            root = mapper.readTree(json);
        } catch (JacksonException unreadable) {
            throw new InvalidEventException("value is not JSON");
        }
        if (root == null || !root.isObject()) {
            throw new InvalidEventException("value is not a JSON object");
        }
        UUID id = readId(root.get("id"));
        long version = readVersion(root.get("version"));
        String change = readChange(root.get("change"));
        Instant occurredAt = readOccurredAt(root.get("occurredAt"));
        T data = readData(mapper, root.get("data"), dataType, change);
        return new EventEnvelope<>(id, version, change, occurredAt, data);
    }

    private static UUID readId(JsonNode node) {
        if (node == null || !node.isString()) {
            throw new InvalidEventException("id is missing");
        }
        try {
            return UUID.fromString(node.asString());
        } catch (IllegalArgumentException notUuid) {
            throw new InvalidEventException("id is not a UUID");
        }
    }

    private static long readVersion(JsonNode node) {
        if (node == null || !node.isIntegralNumber() || !node.canConvertToLong() || node.asLong() < 1) {
            throw new InvalidEventException("version is missing or below 1");
        }
        return node.asLong();
    }

    private static String readChange(JsonNode node) {
        if (node == null || !node.isString()) {
            throw new InvalidEventException("change is missing");
        }
        try {
            return ChangeType.of(node.asString()).value();
        } catch (IllegalArgumentException notAWord) {
            throw new InvalidEventException("change is not a change word");
        }
    }

    private static Instant readOccurredAt(JsonNode node) {
        if (node == null || !node.isString()) {
            throw new InvalidEventException("occurredAt is missing");
        }
        try {
            return Instant.parse(node.asString());
        } catch (DateTimeParseException notInstant) {
            throw new InvalidEventException("occurredAt is not an ISO-8601 instant");
        }
    }

    private static <T> T readData(JsonMapper mapper, JsonNode node, Class<T> dataType, String change) {
        if (node == null || node.isNull()) {
            if (!ChangeType.DELETED.value().equals(change)) {
                throw new InvalidEventException("data is missing on a change other than DELETED");
            }
            return null;
        }
        try {
            return mapper.treeToValue(node, dataType);
        } catch (JacksonException notTheView) {
            throw new InvalidEventException("data does not match " + dataType.getSimpleName());
        }
    }
}

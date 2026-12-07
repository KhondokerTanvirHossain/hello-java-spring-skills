package com.elioo.appointment.core.messaging;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * One row to write to {@code outbox_event} (spec §5.3).
 *
 * @param id      the event's id, also its {@code ce_id} header
 * @param topic   the topic it goes to
 * @param key     the entity id as text
 * @param headers the CloudEvents and trace headers
 * @param payload the envelope as JSON; {@code null} is a tombstone
 */
public record OutboxEvent(UUID id, String topic, String key, Map<String, String> headers, String payload) {

    public OutboxEvent {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(topic, "topic");
        Objects.requireNonNull(key, "key");
        headers = headers == null ? Map.of() : Map.copyOf(headers);
    }

    public boolean isTombstone() {
        return payload == null;
    }
}

package com.elioo.appointment.core.messaging;

import java.util.Map;
import java.util.UUID;

/**
 * An unpublished {@code outbox_event} row as the relay reads it (spec §5.3): sent in {@code seq}
 * order.
 *
 * @param seq     the row's place in the outbox, the order of sending
 * @param id      the event's id ({@code ce_id})
 * @param topic   the topic it goes to
 * @param key     the record key
 * @param headers the record headers
 * @param payload the record value; {@code null} is a tombstone
 */
public record OutboxRow(long seq, UUID id, String topic, String key, Map<String, String> headers, String payload) {

    public OutboxRow {
        headers = headers == null ? Map.of() : Map.copyOf(headers);
    }
}

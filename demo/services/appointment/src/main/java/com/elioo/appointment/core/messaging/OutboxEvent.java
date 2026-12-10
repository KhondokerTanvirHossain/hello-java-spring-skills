package com.elioo.appointment.core.messaging;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * One row to write to {@code outbox_event} (spec §5.3).
 *
 * @param id       the event's id, also its {@code ce_id} header
 * @param topic    the topic it goes to
 * @param key      the record key ({@link EventKey}): the entity id as text, after its tenant with tenancy
 * @param headers  the CloudEvents and trace headers, and {@code tenant-id} with tenancy
 * @param payload  the envelope as JSON; {@code null} is a tombstone
 * @param tenantId the tenant whose transaction writes the event (P51), null without one. It is in the key and the
 *                 headers; the row's {@code tenant_id} column takes it from the transaction, never from here (R9)
 */
public record OutboxEvent(UUID id, String topic, String key, Map<String, String> headers, String payload,
        String tenantId) {

    public OutboxEvent {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(topic, "topic");
        Objects.requireNonNull(key, "key");
        headers = headers == null ? Map.of() : Map.copyOf(headers);
    }

    /** An event with no tenant: a topic whose value is no entity envelope (the audit trail's), or a service without tenancy. */
    public OutboxEvent(UUID id, String topic, String key, Map<String, String> headers, String payload) {
        this(id, topic, key, headers, payload, null);
    }

    public boolean isTombstone() {
        return payload == null;
    }
}

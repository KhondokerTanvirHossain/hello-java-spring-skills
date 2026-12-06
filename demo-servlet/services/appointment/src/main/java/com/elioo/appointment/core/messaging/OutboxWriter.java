package com.elioo.appointment.core.messaging;

import java.sql.Types;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import tools.jackson.databind.json.JsonMapper;

/**
 * Writes a published entity's change to {@code outbox_event} in the caller's transaction (P50,
 * spec §5.3): the change and its event commit together or not at all, and the relay sends the
 * event later. Without a transaction the write is refused: an event written alone could describe
 * a change that rolled back.
 *
 * <p>The row stores the request's {@code traceparent} and {@code userId} baggage (spec §5.5), read
 * from the request's thread.
 */
public final class OutboxWriter {

    private final JdbcClient jdbcClient;
    private final OutboxEventFactory events;
    private final JsonMapper mapper;
    private final String insert;

    public OutboxWriter(JdbcClient jdbcClient, OutboxEventFactory events, JsonMapper mapper,
            MessagingProperties properties) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient");
        this.events = Objects.requireNonNull(events, "events");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        // The table name is validated (MessagingProperties: <schema>.outbox_event), never a value.
        this.insert = "INSERT INTO " + properties.outboxTable() + " (id, topic, event_key, headers, payload)"
                + " VALUES (:id, :topic, :key, CAST(:headers AS jsonb), CAST(:payload AS jsonb))";
    }

    /**
     * Inserts the event, or for {@code DELETED} the event then its tombstone, in the caller's
     * transaction.
     *
     * @param topic   {@code <service>.<entity>.v<n>}
     * @param key     the entity's id
     * @param change  what happened
     * @param version the entity's version after this change
     * @param data    the topic's public view; ignored on {@code DELETED}
     * @throws IllegalStateException without an actual transaction
     */
    public void write(String topic, UUID key, ChangeType change, long version, Object data) {
        requireTransaction();
        // In order: the tombstone's seq follows its event's.
        for (OutboxEvent event : events.eventsFor(topic, key, change, version, data)) {
            insert(event);
        }
    }

    /**
     * Inserts events built elsewhere, in order, in the caller's transaction: for a topic whose value
     * is not an entity envelope (the audit trail's {@code core/audit/AuditOutbox}).
     *
     * @throws IllegalStateException without an actual transaction
     */
    public void writeEvents(List<OutboxEvent> rows) {
        requireTransaction();
        rows.forEach(this::insert);
    }

    private static void requireTransaction() {
        // A synchronization alone is not a transaction (PROPAGATION_SUPPORTS, NOT_SUPPORTED): ask for an actual one.
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("OutboxWriter needs the caller's transaction");
        }
    }

    private void insert(OutboxEvent event) {
        jdbcClient.sql(insert)
                .param("id", event.id())
                .param("topic", event.topic())
                .param("key", event.key())
                .param("headers", mapper.writeValueAsString(event.headers()))
                .param("payload", event.payload(), Types.VARCHAR)
                .update();
    }
}

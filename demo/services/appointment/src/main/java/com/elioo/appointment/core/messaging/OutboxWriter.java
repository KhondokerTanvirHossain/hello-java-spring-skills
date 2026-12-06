package com.elioo.appointment.core.messaging;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.NoTransactionException;
import org.springframework.transaction.reactive.TransactionSynchronizationManager;

import io.micrometer.context.ContextSnapshot;
import io.micrometer.context.ContextSnapshotFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/**
 * Writes a published entity's change to {@code outbox_event} in the caller's transaction (P50,
 * spec §5.3): the change and its event commit together or not at all, and the relay sends the
 * event later. Without a transaction the write is refused: an event written alone could describe
 * a change that rolled back.
 *
 * <p>The row stores the request's {@code traceparent} and {@code userId} baggage (spec §5.5). On
 * this stack they live in the Reactor context, not in thread-locals: they are restored around the
 * capture, from the subscriber's context, as Reactor restores the MDC keys of
 * {@code core/logging/ContextPropagationConfig} around every signal.
 */
public final class OutboxWriter {

    private static final ContextSnapshotFactory SNAPSHOTS = ContextSnapshotFactory.builder().build();

    private final DatabaseClient databaseClient;
    private final OutboxEventFactory events;
    private final JsonMapper mapper;
    private final String insert;

    public OutboxWriter(DatabaseClient databaseClient, OutboxEventFactory events, JsonMapper mapper,
            MessagingProperties properties) {
        this.databaseClient = Objects.requireNonNull(databaseClient, "databaseClient");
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
     * @return completes once the rows are written; {@link IllegalStateException} without an actual
     *         transaction
     */
    public Mono<Void> write(String topic, UUID key, ChangeType change, long version, Object data) {
        return requireTransaction()
                .then(Mono.deferContextual(context -> Mono.just(eventsFor(context, topic, key, change, version, data))))
                .flatMapMany(Flux::fromIterable)
                .concatMap(this::insert)   // in order: the tombstone's seq follows its event's
                .then();
    }

    /**
     * Inserts events built elsewhere, in order, in the caller's transaction: for a topic whose value
     * is not an entity envelope (the audit trail's {@code core/audit/AuditOutbox}).
     *
     * @return completes once the rows are written; {@link IllegalStateException} without an actual
     *         transaction
     */
    public Mono<Void> writeEvents(List<OutboxEvent> rows) {
        return requireTransaction()
                .thenMany(Flux.fromIterable(rows))
                .concatMap(this::insert)
                .then();
    }

    private static Mono<Void> requireTransaction() {
        // A transaction context is not a transaction (PROPAGATION_SUPPORTS, NOT_SUPPORTED): ask for an actual one.
        return TransactionSynchronizationManager.forCurrentTransaction()
                .onErrorMap(NoTransactionException.class, e -> noTransaction())
                .filter(TransactionSynchronizationManager::isActualTransactionActive)
                .switchIfEmpty(Mono.error(OutboxWriter::noTransaction))
                .then();
    }

    /** The events, built with the request's trace context restored from the Reactor context. */
    private List<OutboxEvent> eventsFor(Object context, String topic, UUID key, ChangeType change, long version,
            Object data) {
        try (ContextSnapshot.Scope scope = SNAPSHOTS.setThreadLocalsFrom(context)) {
            return events.eventsFor(topic, key, change, version, data);
        }
    }

    private Mono<Long> insert(OutboxEvent event) {
        DatabaseClient.GenericExecuteSpec spec = databaseClient.sql(insert)
                .bind("id", event.id())
                .bind("topic", event.topic())
                .bind("key", event.key())
                .bind("headers", mapper.writeValueAsString(event.headers()));
        spec = event.isTombstone() ? spec.bindNull("payload", String.class) : spec.bind("payload", event.payload());
        return spec.fetch().rowsUpdated();
    }

    private static IllegalStateException noTransaction() {
        return new IllegalStateException("OutboxWriter needs the caller's transaction");
    }
}

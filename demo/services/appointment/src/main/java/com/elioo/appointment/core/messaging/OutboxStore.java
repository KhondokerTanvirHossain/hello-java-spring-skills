package com.elioo.appointment.core.messaging;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.reactive.TransactionalOperator;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * The relay's reads and writes of {@code outbox_event} (P50, spec §5.3). The unpublished rows are
 * read with no transaction, since the sends that follow must hold none; marking them published is
 * one short transaction; housekeeping deletes published rows a chunk at a time. Times come from
 * the {@link Clock}.
 *
 * <p>Not final: a test may stand a delegating subclass in for it.
 */
public class OutboxStore {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, String>> HEADERS = new TypeReference<>() { };

    private final DatabaseClient db;
    private final TransactionalOperator tx;
    private final Clock clock;
    private final String selectUnpublished;
    private final String markPublished;
    private final String deletePublished;
    private final String backlog;

    /**
     * @param outboxTable {@code <schema>.outbox_event}, as {@code MessagingProperties} validated it;
     *                    never a value from a request
     */
    public OutboxStore(DatabaseClient db, TransactionalOperator tx, String outboxTable, Clock clock) {
        this.db = Objects.requireNonNull(db, "db");
        this.tx = Objects.requireNonNull(tx, "tx");
        this.clock = Objects.requireNonNull(clock, "clock");
        Objects.requireNonNull(outboxTable, "outboxTable");
        this.selectUnpublished = "SELECT seq, id, topic, event_key, headers::text AS headers, payload::text AS payload"
                + " FROM " + outboxTable + " WHERE published_at IS NULL ORDER BY seq LIMIT :limit";
        this.markPublished = "UPDATE " + outboxTable + " SET published_at = :now"
                + " WHERE seq IN (:seqs) AND published_at IS NULL";
        this.deletePublished = "DELETE FROM " + outboxTable + " WHERE seq IN (SELECT seq FROM " + outboxTable
                + " WHERE published_at < :cutoff ORDER BY published_at LIMIT :limit)";
        this.backlog = "SELECT count(*) AS waiting, min(created_at) AS oldest FROM " + outboxTable
                + " WHERE published_at IS NULL";
    }

    /** Up to {@code limit} unpublished rows in {@code seq} order, read with no transaction. */
    public Flux<OutboxRow> unpublished(int limit) {
        return db.sql(selectUnpublished)
                .bind("limit", limit)
                .map(row -> new OutboxRow(
                        Objects.requireNonNull(row.get("seq", Long.class)),
                        row.get("id", UUID.class),
                        row.get("topic", String.class),
                        row.get("event_key", String.class),
                        JSON.readValue(row.get("headers", String.class), HEADERS),
                        row.get("payload", String.class)))
                .all();
    }

    /**
     * Marks the named rows published at the clock's time, in one short transaction; other rows,
     * and rows already marked, are left as they are.
     *
     * @return how many rows were marked
     */
    public Mono<Long> markPublished(List<Long> seqs) {
        if (seqs.isEmpty()) {
            return Mono.just(0L);
        }
        return db.sql(markPublished)
                .bind("now", OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))
                .bind("seqs", seqs)
                .fetch().rowsUpdated()
                .as(tx::transactional);
    }

    /**
     * Deletes at most {@code limit} rows published before {@code cutoff}, the oldest first: one
     * chunk of housekeeping. Unpublished rows are never deleted.
     *
     * @return how many rows were deleted; fewer than {@code limit} means none is left
     */
    public Mono<Long> deletePublishedBefore(Instant cutoff, int limit) {
        return db.sql(deletePublished)
                .bind("cutoff", OffsetDateTime.ofInstant(cutoff, ZoneOffset.UTC))
                .bind("limit", limit)
                .fetch().rowsUpdated();
    }

    /** How many rows wait, and how long the oldest has waited by the clock (zero when none). */
    public Mono<Backlog> backlog() {
        return db.sql(backlog)
                .map(row -> backlogOf(row.get("waiting", Long.class), row.get("oldest", OffsetDateTime.class)))
                .one();
    }

    private Backlog backlogOf(Long waiting, OffsetDateTime oldest) {
        if (waiting == null || waiting == 0 || oldest == null) {
            return new Backlog(0, Duration.ZERO);
        }
        Duration age = Duration.between(oldest.toInstant(), clock.instant());
        return new Backlog(waiting, age.isNegative() ? Duration.ZERO : age);
    }
}

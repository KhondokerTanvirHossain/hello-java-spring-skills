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

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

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

    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final String selectUnpublished;
    private final String markPublished;
    private final String deletePublished;
    private final String backlog;

    /**
     * @param outboxTable {@code <schema>.outbox_event}, as {@code MessagingProperties} validated it;
     *                    never a value from a request
     */
    public OutboxStore(JdbcClient db, TransactionTemplate tx, String outboxTable, Clock clock) {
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
    public List<OutboxRow> unpublished(int limit) {
        return db.sql(selectUnpublished)
                .param("limit", limit)
                .query((rs, rowNum) -> new OutboxRow(
                        rs.getLong("seq"),
                        rs.getObject("id", UUID.class),
                        rs.getString("topic"),
                        rs.getString("event_key"),
                        JSON.readValue(rs.getString("headers"), HEADERS),
                        rs.getString("payload")))
                .list();
    }

    /**
     * Marks the named rows published at the clock's time, in one short transaction; other rows,
     * and rows already marked, are left as they are.
     *
     * @return how many rows were marked
     */
    public long markPublished(List<Long> seqs) {
        if (seqs.isEmpty()) {
            return 0;
        }
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        Integer marked = tx.execute(status -> db.sql(markPublished)
                .param("now", now)
                .param("seqs", seqs)
                .update());
        return marked == null ? 0 : marked;
    }

    /**
     * Deletes at most {@code limit} rows published before {@code cutoff}, the oldest first: one
     * chunk of housekeeping. Unpublished rows are never deleted.
     *
     * @return how many rows were deleted; fewer than {@code limit} means none is left
     */
    public long deletePublishedBefore(Instant cutoff, int limit) {
        return db.sql(deletePublished)
                .param("cutoff", OffsetDateTime.ofInstant(cutoff, ZoneOffset.UTC))
                .param("limit", limit)
                .update();
    }

    /** How many rows wait, and how long the oldest has waited by the clock (zero when none). */
    public Backlog backlog() {
        return db.sql(backlog)
                .query((rs, rowNum) -> backlogOf(rs.getLong("waiting"), rs.getObject("oldest", OffsetDateTime.class)))
                .single();
    }

    private Backlog backlogOf(long waiting, OffsetDateTime oldest) {
        if (waiting == 0 || oldest == null) {
            return new Backlog(0, Duration.ZERO);
        }
        Duration age = Duration.between(oldest.toInstant(), clock.instant());
        return new Backlog(waiting, age.isNegative() ? Duration.ZERO : age);
    }
}

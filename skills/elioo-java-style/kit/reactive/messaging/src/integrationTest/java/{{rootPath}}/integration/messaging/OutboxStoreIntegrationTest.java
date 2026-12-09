package {{root}}.integration.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.reactive.TransactionalOperator;

import {{root}}.core.messaging.Backlog;
import {{root}}.core.messaging.MessagingProperties;
import {{root}}.core.messaging.OutboxRow;
import {{root}}.core.messaging.OutboxStore;
import {{root}}.core.util.Ids;

/**
 * {@link OutboxStore} on the reactive stack against real Postgres (P50, spec §5.3): the relay's
 * reads and writes of {@code outbox_event}. The rows are put and read through the tests' own connection
 * ({@code testData}); with tenancy (P51) the table is {@code platform.outbox_event}, its rows the
 * default tenant's, and the store reads, marks and deletes them as the relay does, with no tenant
 * (R9). The servlet stack's test of the same name asks the same questions and expects the same
 * answers.
 */
@DisplayName("OutboxStore on the reactive stack")
class OutboxStoreIntegrationTest extends AbstractMessagingIntegrationTest {

    private static final String TOPIC = "{{service}}.probe.v1";
    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    @Autowired
    private TransactionalOperator transaction;

    @Autowired
    private MessagingProperties messagingProperties;

    private OutboxStore store;
    /** {@code elioo.messaging.outbox-table}: the service's own, or {@code platform.outbox_event} with tenancy. */
    private String outbox;

    @BeforeEach
    void store() {
        outbox = messagingProperties.outboxTable();
        store = new OutboxStore(databaseClient, transaction, outbox, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    /** Inserts one row as the writer would, with the times given; returns its seq. */
    private long insert(String key, String payload, Instant createdAt, Instant publishedAt) {
        DatabaseClient.GenericExecuteSpec spec = testData.sql("INSERT INTO " + outbox
                        + " (id, topic, event_key, headers, payload, created_at, published_at)"
                        + " VALUES (:id, :topic, :key, CAST(:headers AS jsonb), CAST(:payload AS jsonb),"
                        + " :createdAt, :publishedAt) RETURNING seq")
                .bind("id", Ids.newId())
                .bind("topic", TOPIC)
                .bind("key", key)
                .bind("headers", "{\"ce_type\": \"{{service}}.probe.CREATED\"}")
                .bind("createdAt", OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC));
        spec = payload == null ? spec.bindNull("payload", String.class) : spec.bind("payload", payload);
        spec = publishedAt == null ? spec.bindNull("publishedAt", OffsetDateTime.class)
                : spec.bind("publishedAt", OffsetDateTime.ofInstant(publishedAt, ZoneOffset.UTC));
        return spec.map(row -> row.get("seq", Long.class)).one().block();
    }

    private long insertUnpublished(String key) {
        return insert(key, "{\"version\": 1}", NOW.minusSeconds(60), null);
    }

    /** The seqs still waiting, in order. */
    private List<Long> waiting() {
        return testData.sql("SELECT seq FROM " + outbox + " WHERE published_at IS NULL ORDER BY seq")
                .map(row -> row.get("seq", Long.class))
                .all().collectList().block();
    }

    private List<Long> allSeqs() {
        return testData.sql("SELECT seq FROM " + outbox + " ORDER BY seq")
                .map(row -> row.get("seq", Long.class))
                .all().collectList().block();
    }

    @Test
    @DisplayName("unpublished reads the waiting rows in seq order, at most the limit, with headers and tombstones")
    void unpublishedInSeqOrderUpToLimit() {
        long first = insertUnpublished("k1");
        insert("k0", "{\"version\": 1}", NOW.minusSeconds(90), NOW.minusSeconds(30));   // published: skipped
        long second = insert("k2", null, NOW.minusSeconds(60), null);                    // a tombstone
        long third = insertUnpublished("k3");
        insertUnpublished("k4");

        List<OutboxRow> rows = store.unpublished(3).collectList().block();

        assertThat(rows).extracting(OutboxRow::seq).containsExactly(first, second, third);
        OutboxRow row = rows.get(0);
        assertThat(row.id()).isNotNull();
        assertThat(row.topic()).isEqualTo(TOPIC);
        assertThat(row.key()).isEqualTo("k1");
        assertThat(row.headers()).isEqualTo(Map.of("ce_type", "{{service}}.probe.CREATED"));
        assertThat(row.payload()).contains("\"version\"");
        assertThat(rows.get(1).payload()).isNull();
    }

    @Test
    @DisplayName("markPublished marks only the seqs it is given, at the clock's time")
    void markPublishedOnlyNamedSeqs() {
        long first = insertUnpublished("k1");
        long second = insertUnpublished("k2");
        long third = insertUnpublished("k3");

        Long marked = store.markPublished(List.of(first, third)).block();

        assertThat(marked).isEqualTo(2L);
        assertThat(waiting()).containsExactly(second);
        OffsetDateTime publishedAt = testData.sql("SELECT published_at FROM " + outbox + " WHERE seq = :seq")
                .bind("seq", first)
                .map(row -> row.get("published_at", OffsetDateTime.class))
                .one().block();
        assertThat(publishedAt.toInstant()).isEqualTo(NOW);
        assertThat(store.markPublished(List.of()).block()).isZero();
    }

    @Test
    @DisplayName("deletePublishedBefore deletes old published rows, a chunk at a time, and keeps unpublished and recent ones")
    void deletePublishedBeforeKeepsUnpublishedAndRecent() {
        Instant cutoff = NOW.minus(Duration.ofDays(7));
        insert("old1", "{}", NOW.minus(Duration.ofDays(9)), NOW.minus(Duration.ofDays(8)));
        insert("old2", "{}", NOW.minus(Duration.ofDays(9)), NOW.minus(Duration.ofDays(8)));
        insert("old3", "{}", NOW.minus(Duration.ofDays(9)), NOW.minus(Duration.ofDays(8)));
        long recent = insert("recent", "{}", NOW.minus(Duration.ofDays(9)), NOW.minus(Duration.ofDays(6)));
        long waitingOld = insert("waiting", "{}", NOW.minus(Duration.ofDays(9)), null);

        assertThat(store.deletePublishedBefore(cutoff, 2).block()).isEqualTo(2L);
        assertThat(store.deletePublishedBefore(cutoff, 2).block()).isEqualTo(1L);
        assertThat(store.deletePublishedBefore(cutoff, 2).block()).isZero();

        assertThat(allSeqs()).containsExactly(recent, waitingOld);
    }

    @Test
    @DisplayName("backlog counts the waiting rows and ages the oldest by the clock; empty is zero and zero")
    void backlogCountsAndAges() {
        assertThat(store.backlog().block()).isEqualTo(new Backlog(0, Duration.ZERO));

        insert("published", "{}", NOW.minusSeconds(600), NOW.minusSeconds(500));   // older, but sent
        insert("k1", "{}", NOW.minusSeconds(90), null);
        insert("k2", "{}", NOW.minusSeconds(30), null);

        assertThat(store.backlog().block()).isEqualTo(new Backlog(2, Duration.ofSeconds(90)));
    }
}

package {{root}}.integration.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Types;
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
import org.springframework.transaction.support.TransactionTemplate;

import {{root}}.core.messaging.Backlog;
import {{root}}.core.messaging.MessagingProperties;
import {{root}}.core.messaging.OutboxRow;
import {{root}}.core.messaging.OutboxStore;
import {{root}}.core.util.Ids;

/**
 * {@link OutboxStore} on the servlet stack against real Postgres (P50, spec §5.3): the relay's
 * reads and writes of {@code outbox_event}. The rows are put and read through the tests' own connection
 * ({@code testData}); with tenancy (P51) the table is {@code platform.outbox_event}, its rows the
 * default tenant's, and the store reads, marks and deletes them as the relay does, with no tenant
 * (R9). The reactive stack's test of the same name asks the same questions and expects the same
 * answers.
 */
@DisplayName("OutboxStore on the servlet stack")
class OutboxStoreIntegrationTest extends AbstractMessagingIntegrationTest {

    private static final String TOPIC = "{{service}}.probe.v1";
    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    @Autowired
    private TransactionTemplate transaction;

    @Autowired
    private MessagingProperties messagingProperties;

    private OutboxStore store;
    /** {@code elioo.messaging.outbox-table}: the service's own, or {@code platform.outbox_event} with tenancy. */
    private String outbox;

    @BeforeEach
    void store() {
        outbox = messagingProperties.outboxTable();
        store = new OutboxStore(jdbcClient, transaction, outbox, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    /** Inserts one row as the writer would, with the times given; returns its seq. */
    private long insert(String key, String payload, Instant createdAt, Instant publishedAt) {
        return testData.sql("INSERT INTO " + outbox
                        + " (id, topic, event_key, headers, payload, created_at, published_at)"
                        + " VALUES (:id, :topic, :key, CAST(:headers AS jsonb), CAST(:payload AS jsonb),"
                        + " :createdAt, :publishedAt) RETURNING seq")
                .param("id", Ids.newId())
                .param("topic", TOPIC)
                .param("key", key)
                .param("headers", "{\"ce_type\": \"{{service}}.probe.CREATED\"}")
                .param("payload", payload, Types.VARCHAR)
                .param("createdAt", OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC))
                .param("publishedAt", publishedAt == null ? null : OffsetDateTime.ofInstant(publishedAt, ZoneOffset.UTC),
                        Types.TIMESTAMP_WITH_TIMEZONE)
                .query(Long.class)
                .single();
    }

    private long insertUnpublished(String key) {
        return insert(key, "{\"version\": 1}", NOW.minusSeconds(60), null);
    }

    /** The seqs still waiting, in order. */
    private List<Long> waiting() {
        return testData.sql("SELECT seq FROM " + outbox + " WHERE published_at IS NULL ORDER BY seq")
                .query(Long.class)
                .list();
    }

    private List<Long> allSeqs() {
        return testData.sql("SELECT seq FROM " + outbox + " ORDER BY seq").query(Long.class).list();
    }

    @Test
    @DisplayName("unpublished reads the waiting rows in seq order, at most the limit, with headers and tombstones")
    void unpublishedInSeqOrderUpToLimit() {
        long first = insertUnpublished("k1");
        insert("k0", "{\"version\": 1}", NOW.minusSeconds(90), NOW.minusSeconds(30));   // published: skipped
        long second = insert("k2", null, NOW.minusSeconds(60), null);                    // a tombstone
        long third = insertUnpublished("k3");
        insertUnpublished("k4");

        List<OutboxRow> rows = store.unpublished(3);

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

        long marked = store.markPublished(List.of(first, third));

        assertThat(marked).isEqualTo(2L);
        assertThat(waiting()).containsExactly(second);
        OffsetDateTime publishedAt = testData.sql("SELECT published_at FROM " + outbox + " WHERE seq = :seq")
                .param("seq", first)
                .query(OffsetDateTime.class)
                .single();
        assertThat(publishedAt.toInstant()).isEqualTo(NOW);
        assertThat(store.markPublished(List.of())).isZero();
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

        assertThat(store.deletePublishedBefore(cutoff, 2)).isEqualTo(2L);
        assertThat(store.deletePublishedBefore(cutoff, 2)).isEqualTo(1L);
        assertThat(store.deletePublishedBefore(cutoff, 2)).isZero();

        assertThat(allSeqs()).containsExactly(recent, waitingOld);
    }

    @Test
    @DisplayName("backlog counts the waiting rows and ages the oldest by the clock; empty is zero and zero")
    void backlogCountsAndAges() {
        assertThat(store.backlog()).isEqualTo(new Backlog(0, Duration.ZERO));

        insert("published", "{}", NOW.minusSeconds(600), NOW.minusSeconds(500));   // older, but sent
        insert("k1", "{}", NOW.minusSeconds(90), null);
        insert("k2", "{}", NOW.minusSeconds(30), null);

        assertThat(store.backlog()).isEqualTo(new Backlog(2, Duration.ofSeconds(90)));
    }
}

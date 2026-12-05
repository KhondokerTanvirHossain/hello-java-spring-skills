package {{root}}.integration.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.NestedTestConfiguration;
import org.springframework.test.context.NestedTestConfiguration.EnclosingConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.reactive.TransactionalOperator;

import {{root}}.core.messaging.ChangeType;
import {{root}}.core.messaging.MessagingProperties;
import {{root}}.core.messaging.OutboxRelay;
import {{root}}.core.messaging.OutboxWriter;
import {{root}}.core.messaging.RepublishRunner;
import {{root}}.core.messaging.Republisher;
import {{root}}.core.util.Ids;
import {{root}}.integration.AbstractIntegrationTest;

import reactor.core.publisher.Mono;

/**
 * Republish on the reactive stack against real Postgres and Kafka (P50, spec §5.3): a topic's
 * {@link Republisher} writes every live row to the outbox as {@code UPDATED} at its current
 * version, a page per transaction; and a run started with {@code elioo.messaging.republish}
 * starts neither the relay nor a listener. The probe republisher pages {@code published_probe},
 * whose table this test makes with {@code BaseRepositoryIntegrationTest}'s DDL. The servlet
 * stack's test of the same name asks the same questions and expects the same answers.
 *
 * <p>The republish-mode and messaging-off checks run in contexts of their own, closed after them
 * ({@link DirtiesContext}): their listener containers never start, so they never join the probe's
 * group, and the shared messaging context is left as it was.
 */
@DisplayName("Republish on the reactive stack")
class RepublishIntegrationTest extends AbstractMessagingIntegrationTest {

    static final String TOPIC = "kit.published-probe.v1";
    private static final String TABLE = SCHEMA + ".published_probe";
    private static final String OUTBOX = SCHEMA + ".outbox_event";
    /** Smaller than the live rows: the republisher must page. */
    private static final int PAGE_SIZE = 2;
    private static final Instant EARLIER = Instant.parse("2026-11-20T08:00:00Z");

    @Autowired
    private OutboxWriter writer;

    @Autowired
    private TransactionalOperator transaction;

    /** {@code BaseRepositoryIntegrationTest}'s {@code published_probe}, created before the first test, dropped after the last. */
    @BeforeAll
    static void createTable(@Autowired DatabaseClient client) {
        client.sql("DROP TABLE IF EXISTS " + TABLE).then().block();
        client.sql("""
                CREATE TABLE %s (
                    id          uuid        PRIMARY KEY,
                    owner_id    uuid        NOT NULL,
                    label       text        NOT NULL,
                    version     bigint      NOT NULL DEFAULT 1,
                    created_by  text        NOT NULL,
                    created_at  timestamptz NOT NULL,
                    updated_by  text        NOT NULL,
                    updated_at  timestamptz NOT NULL,
                    deleted_at  timestamptz
                )
                """.formatted(TABLE)).then().block();
    }

    @AfterAll
    static void dropTable(@Autowired DatabaseClient client) {
        client.sql("DROP TABLE IF EXISTS " + TABLE).then().block();
    }

    /** The probe topic's public view. */
    record PublishedProbeChangedV1(String label) { }

    /** A live row as the republisher reads it. */
    record Live(UUID id, String label, long version) { }

    /** An outbox row as the test compares it. */
    record Written(String key, String change, long version, String label) { }

    /**
     * A slice's republisher in miniature: the live rows by id, {@code pageSize} at a time, each
     * page read and written to the outbox in its own transaction, so no transaction grows with the
     * table. The next page is asked for only once the last one has committed.
     */
    static final class PublishedProbeRepublisher implements Republisher {

        private static final UUID BEFORE_FIRST = new UUID(0, 0);
        private static final String PAGE = "SELECT id, label, version FROM " + TABLE
                + " WHERE deleted_at IS NULL AND id > :after ORDER BY id LIMIT :limit";

        private final DatabaseClient db;
        private final TransactionalOperator transaction;
        private final OutboxWriter writer;
        private final int pageSize;
        private final AtomicInteger pages = new AtomicInteger();

        PublishedProbeRepublisher(DatabaseClient db, TransactionalOperator transaction, OutboxWriter writer,
                int pageSize) {
            this.db = db;
            this.transaction = transaction;
            this.writer = writer;
            this.pageSize = pageSize;
        }

        @Override
        public String topic() {
            return TOPIC;
        }

        @Override
        public Mono<Long> republishAll() {
            return writePage(BEFORE_FIRST)
                    .expand(page -> page.size() < pageSize ? Mono.empty() : writePage(page.getLast().id()))
                    .reduce(0L, (count, page) -> count + page.size());
        }

        private Mono<List<Live>> writePage(UUID after) {
            return db.sql(PAGE)
                    .bind("after", after)
                    .bind("limit", pageSize)
                    .map(row -> new Live(row.get("id", UUID.class), row.get("label", String.class),
                            row.get("version", Long.class)))
                    .all()
                    .concatMap(row -> writer.write(TOPIC, row.id(), ChangeType.UPDATED, row.version(),
                            new PublishedProbeChangedV1(row.label())).thenReturn(row))
                    .collectList()
                    .as(transaction::transactional)
                    .doOnSubscribe(subscription -> pages.incrementAndGet());
        }

        int pages() {
            return pages.get();
        }
    }

    private UUID insert(String label, long version, Instant deletedAt) {
        UUID id = Ids.newId();
        DatabaseClient.GenericExecuteSpec spec = databaseClient.sql("""
                INSERT INTO %s (id, owner_id, label, version, created_by, created_at, updated_by, updated_at, deleted_at)
                VALUES (:id, :owner, :label, :version, 'seeder', :earlier, 'seeder', :earlier, :deletedAt)
                """.formatted(TABLE))
                .bind("id", id)
                .bind("owner", Ids.newId())
                .bind("label", label)
                .bind("version", version)
                .bind("earlier", EARLIER);
        (deletedAt == null ? spec.bindNull("deletedAt", Instant.class) : spec.bind("deletedAt", deletedAt))
                .then().block();
        return id;
    }

    private List<Written> written() {
        return databaseClient.sql("""
                SELECT event_key, payload->>'change' AS change, (payload->>'version')::bigint AS version,
                       payload->'data'->>'label' AS label
                FROM %s WHERE topic = :topic ORDER BY seq
                """.formatted(OUTBOX))
                .bind("topic", TOPIC)
                .map(row -> new Written(row.get("event_key", String.class), row.get("change", String.class),
                        row.get("version", Long.class), row.get("label", String.class)))
                .all()
                .collectList()
                .block();
    }

    @Test
    @DisplayName("every live row is written once, as UPDATED at its current version; a soft-deleted row is not")
    void republishWritesEveryLiveEntityOnce() {
        UUID first = insert("first", 1, null);
        UUID second = insert("second", 4, null);
        UUID third = insert("third", 9, null);
        insert("gone", 2, EARLIER);
        PublishedProbeRepublisher republisher = new PublishedProbeRepublisher(databaseClient, transaction, writer,
                PAGE_SIZE);

        Long count = republisher.republishAll().block();

        assertThat(count).isEqualTo(3);
        assertThat(republisher.pages()).isEqualTo(2);
        assertThat(written()).containsExactlyInAnyOrder(
                new Written(first.toString(), "UPDATED", 1, "first"),
                new Written(second.toString(), "UPDATED", 4, "second"),
                new Written(third.toString(), "UPDATED", 9, "third"));
    }

    /** A run started with {@code --elioo.messaging.republish}, messaging and the relay switched on. */
    @Nested
    @DisplayName("in a run that republishes a topic")
    @TestPropertySource(properties = {"elioo.messaging.relay.enabled=true", "elioo.messaging.republish=" + TOPIC})
    @Import(ProbeViewListener.Wiring.class)
    @DirtiesContext
    class RepublishMode {

        /** The real runner would republish and close this context: here it does nothing (RepublishRunnerTest). */
        @MockitoBean
        private RepublishRunner republishRunner;

        @Autowired
        private MessagingProperties properties;

        @Autowired
        private OutboxRelay relay;

        @Autowired
        private KafkaListenerEndpointRegistry listeners;

        @Test
        @DisplayName("the relay and the listener containers exist but do not start")
        void relayAndListenersDoNotStartInRepublishMode() {
            assertThat(properties.enabled()).isTrue();
            assertThat(properties.republishing()).isTrue();
            assertThat(relay.isRunning()).isFalse();
            assertThat(listeners.getListenerContainers()).isNotEmpty()
                    .noneMatch(MessageListenerContainer::isRunning)
                    .noneMatch(MessageListenerContainer::isAutoStartup);
        }
    }

    /**
     * A service with {@code elioo.messaging.enabled} off ({@code messaging.properties}' default):
     * not this class's messaging configuration, whose dynamic property switches it on, but the
     * plain integration base with the test broker.
     */
    @Nested
    @NestedTestConfiguration(EnclosingConfiguration.OVERRIDE)
    @DisplayName("with elioo.messaging.enabled off")
    @Import(ProbeViewListener.Wiring.class)
    @DirtiesContext
    class MessagingOff extends AbstractIntegrationTest {

        @DynamicPropertySource
        static void broker(DynamicPropertyRegistry registry) {
            registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        }

        @Autowired
        private MessagingProperties properties;

        @Autowired
        private ApplicationContext context;

        @Autowired
        private KafkaListenerEndpointRegistry listeners;

        @Test
        @DisplayName("no listener container starts and no relay exists")
        void listenersDoNotStartWhenMessagingIsOff() {
            assertThat(properties.enabled()).isFalse();
            assertThat(context.getBeanProvider(OutboxRelay.class).getIfAvailable()).isNull();
            assertThat(listeners.getListenerContainers()).isNotEmpty()
                    .noneMatch(MessageListenerContainer::isRunning);
        }
    }
}

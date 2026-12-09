package {{root}}.integration.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.MessageListener;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.NestedTestConfiguration;
import org.springframework.test.context.NestedTestConfiguration.EnclosingConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import {{root}}.core.messaging.ChangeType;
import {{root}}.core.messaging.MessagingProperties;
import {{root}}.core.messaging.OutboxRelay;
import {{root}}.core.messaging.OutboxRelays;
import {{root}}.core.messaging.OutboxWriter;
import {{root}}.core.messaging.RepublishRunner;
import {{root}}.core.messaging.Republisher;
import {{root}}.core.util.Ids;
import {{root}}.integration.AbstractIntegrationTest;
import {{root}}.integration.TestTenancy;
import {{root}}.integration.base.PublishedProbeRepository;

/**
 * Republish on the servlet stack against real Postgres and Kafka (P50, spec §5.3): a topic's
 * {@link Republisher} writes every live row to the outbox as {@code UPDATED} at its current
 * version, a page per transaction; and a run started with {@code elioo.messaging.republish}
 * starts neither the relay nor a listener. The probe republisher pages {@code published_probe},
 * whose table this test makes with {@code BaseRepositoryIntegrationTest}'s DDL. The reactive
 * stack's test of the same name asks the same questions and expects the same answers.
 *
 * <p>The republish-mode, repository-backed and messaging-off checks run in contexts of their own,
 * closed after them ({@link DirtiesContext}), from configuration only they import: their listener
 * containers never start, so they never join the probe's group, and the shared messaging context
 * is left as it was.
 */
@DisplayName("Republish on the servlet stack")
class RepublishIntegrationTest extends AbstractMessagingIntegrationTest {

    static final String TOPIC = "kit.published-probe.v1";
    /**
     * The probe table, as {@code testData}'s search path finds it: the service's schema, or with tenants in schemas of
     * their own (P51) the default tenant's, where the republisher reads it in that tenant's transaction.
     */
    private static final String TABLE = TestTenancy.placesTenants() ? "published_probe" : SCHEMA + ".published_probe";
    /** Smaller than the live rows: the republisher must page. */
    private static final int PAGE_SIZE = 2;
    /** A page above the R2DBC driver's prefetch (256 rows), and live rows that fill one and start the next. */
    private static final int LARGE_PAGE = 500;
    private static final int LARGE_ROWS = 502;
    private static final Instant EARLIER = Instant.parse("2026-11-20T08:00:00Z");
    private static final Duration WAIT = Duration.ofSeconds(20);
    /** The listener that asks to start whatever the factory says, and the hand-built container's group. */
    private static final String ALWAYS_ON = "kit-republish-always-on";
    private static final String HAND_BUILT = "kit-republish-hand-built";
    private static final String BULK_INSERT = """
            INSERT INTO %s (id, owner_id, label, kind, version, created_by, created_at, updated_by, updated_at)
            SELECT gen_random_uuid(), gen_random_uuid(), 'bulk-' || n, 'A', 1, 'seeder', now(), 'seeder', now()
            FROM generate_series(1, :rows) AS n
            """;

    @Autowired
    private OutboxWriter writer;

    @Autowired
    private TransactionTemplate transaction;

    @Autowired
    private MessagingProperties messagingProperties;

    /**
     * {@code BaseRepositoryIntegrationTest}'s {@code published_probe}, created before the first test through the tests'
     * own connection, dropped after the last; every role may use it (with tenancy the tenant's role reads and writes it),
     * as it is a probe table, never a slice's. The autowired parameter loads the context first, so the schema exists.
     */
    @BeforeAll
    static void createTable(@Autowired JdbcClient contextLoadedFirst) {
        JdbcClient testData = testDataClient();
        testData.sql("DROP TABLE IF EXISTS " + TABLE).update();
        testData.sql("""
                CREATE TABLE %s (
                    id          uuid        PRIMARY KEY,
                    owner_id    uuid        NOT NULL,
                    label       text        NOT NULL,
                    recorded_at timestamptz,
                    kind        text        NOT NULL,
                    ref_id      uuid,
                    version     bigint      NOT NULL DEFAULT 1,
                    created_by  text        NOT NULL,
                    created_at  timestamptz NOT NULL,
                    updated_by  text        NOT NULL,
                    updated_at  timestamptz NOT NULL,
                    deleted_at  timestamptz
                )
                """.formatted(TABLE)).update();
        testData.sql("GRANT ALL ON " + TABLE + " TO PUBLIC").update();
    }

    @AfterAll
    static void dropTable() {
        testDataClient().sql("DROP TABLE IF EXISTS " + TABLE).update();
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
     * table. The page is read {@code FOR SHARE} ({@link Republisher}): a row an uncommitted update
     * holds is read once that update commits, at its new version.
     */
    static final class PublishedProbeRepublisher implements Republisher {

        private static final UUID BEFORE_FIRST = new UUID(0, 0);
        private static final String PAGE = "SELECT id, label, version FROM " + TABLE
                + " WHERE deleted_at IS NULL AND id > :after ORDER BY id LIMIT :limit FOR SHARE";

        private final JdbcClient db;
        private final TransactionTemplate transaction;
        private final OutboxWriter writer;
        private final int pageSize;
        private final AtomicInteger pages = new AtomicInteger();

        PublishedProbeRepublisher(JdbcClient db, TransactionTemplate transaction, OutboxWriter writer, int pageSize) {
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
        public long republishAll() {
            long count = 0;
            UUID after = BEFORE_FIRST;
            List<Live> page;
            do {
                UUID from = after;
                page = Objects.requireNonNull(transaction.execute(status -> writePage(from)));
                count += page.size();
                after = page.isEmpty() ? after : page.getLast().id();
            } while (page.size() == pageSize);
            return count;
        }

        private List<Live> writePage(UUID after) {
            pages.incrementAndGet();
            List<Live> page = db.sql(PAGE)
                    .param("after", after)
                    .param("limit", pageSize)
                    .query((rs, n) -> new Live(rs.getObject("id", UUID.class), rs.getString("label"),
                            rs.getLong("version")))
                    .list();
            page.forEach(row -> writer.write(TOPIC, row.id(), ChangeType.UPDATED, row.version(),
                    new PublishedProbeChangedV1(row.label())));
            return page;
        }

        int pages() {
            return pages.get();
        }
    }

    private UUID insert(String label, long version, Instant deletedAt) {
        UUID id = Ids.newId();
        testData.sql("""
                INSERT INTO %s (id, owner_id, label, kind, version, created_by, created_at, updated_by, updated_at,
                                deleted_at)
                VALUES (:id, :owner, :label, 'A', :version, 'seeder', :earlier, 'seeder', :earlier, :deletedAt)
                """.formatted(TABLE))
                .param("id", id)
                .param("owner", Ids.newId())
                .param("label", label)
                .param("version", version)
                .param("earlier", OffsetDateTime.ofInstant(EARLIER, ZoneOffset.UTC))
                .param("deletedAt", deletedAt == null ? null : OffsetDateTime.ofInstant(deletedAt, ZoneOffset.UTC),
                        Types.TIMESTAMP_WITH_TIMEZONE)
                .update();
        return id;
    }

    /** {@code rows} live rows at version 1, written in one statement. */
    private void insertLive(int rows) {
        testData.sql(BULK_INSERT.formatted(TABLE)).param("rows", rows).update();
    }

    private long writtenCount() {
        return testData.sql("SELECT count(*) FROM " + messagingProperties.outboxTable() + " WHERE topic = :topic")
                .param("topic", TOPIC)
                .query(Long.class)
                .single();
    }

    private List<Written> written() {
        return testData.sql("""
                SELECT event_key, payload->>'change' AS change, (payload->>'version')::bigint AS version,
                       payload->'data'->>'label' AS label
                FROM %s WHERE topic = :topic ORDER BY seq
                """.formatted(messagingProperties.outboxTable()))
                .param("topic", TOPIC)
                .query((rs, n) -> new Written(rs.getString("event_key"), rs.getString("change"),
                        rs.getLong("version"), rs.getString("label")))
                .list();
    }

    /** {@code work}'s answer, with the default tenant bound on this thread, as the runner binds each tenant (P51). */
    private static <T> T asDefaultTenant(Supplier<T> work) {
        try (var tenant = bindDefaultTenant()) {
            return work.get();
        }
    }

    /** The sessions of this database waiting for a row lock. */
    private long lockWaiters() {
        return testData.sql("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database()"
                        + " AND wait_event_type = 'Lock'")
                .query(Long.class)
                .single();
    }

    @Test
    @DisplayName("every live row is written once, as UPDATED at its current version; a soft-deleted row is not")
    void republishWritesEveryLiveEntityOnce() {
        UUID first = insert("first", 1, null);
        UUID second = insert("second", 4, null);
        UUID third = insert("third", 9, null);
        insert("gone", 2, EARLIER);
        PublishedProbeRepublisher republisher = new PublishedProbeRepublisher(jdbcClient, transaction, writer,
                PAGE_SIZE);

        long count = asDefaultTenant(republisher::republishAll);

        assertThat(count).isEqualTo(3);
        assertThat(republisher.pages()).isEqualTo(2);
        assertThat(written()).containsExactlyInAnyOrder(
                new Written(eventKey(first), "UPDATED", 1, "first"),
                new Written(eventKey(second), "UPDATED", 4, "second"),
                new Written(eventKey(third), "UPDATED", 9, "third"));
    }

    @Test
    @DisplayName("a page larger than the driver's prefetch is read to its end before its events are written")
    void republishDrainsAPageLargerThanTheDriverPrefetch() {
        insertLive(LARGE_ROWS);
        PublishedProbeRepublisher republisher = new PublishedProbeRepublisher(jdbcClient, transaction, writer,
                LARGE_PAGE);

        long count = asDefaultTenant(republisher::republishAll);

        assertThat(count).isEqualTo(LARGE_ROWS);
        assertThat(republisher.pages()).isEqualTo(2);
        assertThat(writtenCount()).isEqualTo(LARGE_ROWS);
    }

    @Test
    @DisplayName("a row an uncommitted update holds is republished after that update's event, at its newer version")
    void republishWaitsForAnUncommittedUpdate() throws Exception {
        UUID id = insert("older", 1, null);
        CountDownLatch updated = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        // The update and its event, written but not committed until the test says so.
        CompletableFuture<Void> update = CompletableFuture.runAsync(() -> asDefaultTenant(() -> {
            transaction.executeWithoutResult(status -> {
                jdbcClient.sql("UPDATE " + TABLE + " SET label = 'newer', version = 2 WHERE id = :id")
                        .param("id", id)
                        .update();
                writer.write(TOPIC, id, ChangeType.UPDATED, 2, new PublishedProbeChangedV1("newer"));
                updated.countDown();
                try {
                    assertThat(commit.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            });
            return null;
        }));
        assertThat(updated.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        PublishedProbeRepublisher republisher = new PublishedProbeRepublisher(jdbcClient, transaction, writer,
                PAGE_SIZE);

        CompletableFuture<Long> republish = CompletableFuture.supplyAsync(
                () -> asDefaultTenant(republisher::republishAll));
        // Either it waits for the update's lock, or (reading without a lock) it has already finished.
        await().atMost(WAIT).until(() -> republish.isDone() || lockWaiters() > 0);
        commit.countDown();
        update.get(WAIT.toSeconds(), TimeUnit.SECONDS);
        assertThat(republish.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isEqualTo(1);

        // In seq order, as the relay sends them: the key's last record is its newest version.
        assertThat(written()).extracting(Written::version).containsExactly(2L, 2L);
        assertThat(written()).extracting(Written::label).containsExactly("newer", "newer");
    }

    /**
     * Listeners that would start whatever {@code spring.kafka.listener.auto-startup} says: one that
     * sets {@code autoStartup = "true"} itself, and a container declared as a bean, built by hand
     * without a factory. Each in a group of its own. Not a {@code @TestConfiguration}: a nested one
     * would join every context of this class; only {@link RepublishMode} imports it.
     */
    static class StubbornListeners {

        @Bean
        AlwaysOnListener alwaysOnListener() {
            return new AlwaysOnListener();
        }

        @Bean
        @SuppressWarnings("unchecked")
        ConcurrentMessageListenerContainer<String, String> handBuiltContainer(ConsumerFactory<?, ?> consumerFactory) {
            ContainerProperties properties = new ContainerProperties(ProbeViewListener.TOPIC);
            properties.setGroupId(HAND_BUILT);
            properties.setMessageListener((MessageListener<String, String>) record -> { });
            return new ConcurrentMessageListenerContainer<>((ConsumerFactory<String, String>) consumerFactory,
                    properties);
        }
    }

    /** A listener that asks to start on its own. */
    static class AlwaysOnListener {

        @KafkaListener(id = ALWAYS_ON, groupId = ALWAYS_ON, topics = ProbeViewListener.TOPIC, autoStartup = "true")
        void onRecord(ConsumerRecord<String, String> record) {
            // Never called: the container never starts.
        }
    }

    /**
     * A republisher that reaches a Spring Data repository, as a slice's reaches its repository through
     * its persistence port. The repository needs the mapping context, whose start-up events reach
     * every application listener: a runner that took its republishers when it was made would need
     * this repository while the mapping context is still being made. Not a
     * {@code @TestConfiguration}, for the reason {@link StubbornListeners} gives.
     */
    static class RepositoryBackedRepublisher {

        @Bean
        RepositoryRepublisher repositoryRepublisher(PublishedProbeRepository repository) {
            return new RepositoryRepublisher(repository);
        }
    }

    /** Holds the repository; never run here: the question is whether the context starts. */
    static final class RepositoryRepublisher implements Republisher {

        private final PublishedProbeRepository repository;

        RepositoryRepublisher(PublishedProbeRepository repository) {
            this.repository = repository;
        }

        @Override
        public String topic() {
            return TOPIC;
        }

        @Override
        public long republishAll() {
            return 0;
        }

        PublishedProbeRepository repository() {
            return repository;
        }
    }

    /** The service's context with a republisher that reaches a repository. */
    @Nested
    @DisplayName("with a republisher that reaches a Spring Data repository")
    @Import(RepositoryBackedRepublisher.class)
    @DirtiesContext
    class RepositoryBacked {

        @Autowired
        private ApplicationContext context;

        @Test
        @DisplayName("the context starts: the runner takes its republishers only when it runs")
        void startsWithARepublisherThatReachesARepository() {
            assertThat(context.getBean(RepublishRunner.class)).isNotNull();
            assertThat(context.getBean(RepositoryRepublisher.class).repository()).isNotNull();
            assertThat(context.getBeansOfType(Republisher.class).values()).extracting(Republisher::topic)
                    .containsExactly(TOPIC);
        }
    }

    /** A run started with {@code --elioo.messaging.republish}, messaging and the relay switched on. */
    @Nested
    @DisplayName("in a run that republishes a topic")
    @TestPropertySource(properties = {"elioo.messaging.relay.enabled=true", "elioo.messaging.republish=" + TOPIC})
    @Import({ProbeViewListener.Wiring.class, StubbornListeners.class})
    @DirtiesContext
    class RepublishMode {

        /** The real runner would republish and close this context: here it does nothing (RepublishRunnerTest). */
        @MockitoBean
        private RepublishRunner republishRunner;

        @Autowired
        private MessagingProperties properties;

        @Autowired
        private ObjectProvider<OutboxRelay> relay;

        /** With tenancy, one relay per database (P51). */
        @Autowired
        private ObjectProvider<OutboxRelays> relays;

        @Autowired
        private KafkaListenerEndpointRegistry listeners;

        @Test
        @DisplayName("the relay and every listener container exist but do not start, also one that asks to")
        void relayAndListenersDoNotStartInRepublishMode() {
            assertThat(properties.enabled()).isTrue();
            assertThat(properties.republishing()).isTrue();
            OutboxRelays perDatabase = relays.getIfAvailable();
            assertThat(perDatabase == null ? relay.getObject().isRunning() : perDatabase.isRunning()).isFalse();
            assertThat(listeners.getListenerContainer(ALWAYS_ON)).isNotNull();
            assertThat(listeners.getAllListenerContainers())
                    .anyMatch(container -> HAND_BUILT.equals(container.getGroupId()))
                    .hasSizeGreaterThanOrEqualTo(3)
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
            assertThat(context.getBeanProvider(OutboxRelays.class).getIfAvailable()).isNull();
            assertThat(listeners.getListenerContainers()).isNotEmpty()
                    .noneMatch(MessageListenerContainer::isRunning);
        }
    }
}

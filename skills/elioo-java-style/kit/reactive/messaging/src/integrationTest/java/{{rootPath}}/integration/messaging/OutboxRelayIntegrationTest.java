package {{root}}.integration.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerInterceptor;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.support.SendResult;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.reactive.TransactionalOperator;

import {{root}}.core.messaging.ChangeType;
import {{root}}.core.messaging.CloudEventHeaders;
import {{root}}.core.messaging.MessagingProperties;
import {{root}}.core.messaging.OutboxMetrics;
import {{root}}.core.messaging.OutboxRelay;
import {{root}}.core.messaging.OutboxRelays;
import {{root}}.core.messaging.OutboxSender;
import {{root}}.core.messaging.OutboxStore;
import {{root}}.core.messaging.OutboxWriter;
import {{root}}.core.messaging.RelayLock;
import {{root}}.core.messaging.RoundResult;
import {{root}}.core.messaging.TraceContextCodec;
import {{root}}.core.util.Ids;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.r2dbc.spi.ConnectionFactory;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link OutboxRelay} on the reactive stack against real Postgres and Kafka (P50, spec §5.3): rows
 * go out in {@code seq} order outside any transaction, only the lock holder sends, a failed send
 * marks only the acknowledged prefix, the producer span continues the stored trace (spec §5.5),
 * and housekeeping deletes old published rows and refreshes the backlog gauges. The relays here
 * are built by the test, each round run by it; the wired relay is proven in {@link Wired}. The
 * rows are put and read through the tests' own connection ({@code testData}); with tenancy (P51)
 * the outbox is {@code platform.outbox_event}, written in the default tenant's transaction, and
 * the relay reads, marks and deletes it with no tenant, as the app login (R9). The servlet
 * stack's test of the same name asks the same questions and expects the same answers.
 */
@DisplayName("OutboxRelay on the reactive stack")
class OutboxRelayIntegrationTest extends AbstractMessagingIntegrationTest {

    /** Not the service's own lock id, nor RelayLockIntegrationTest's or KafkaOutageIntegrationTest's. */
    private static final long LOCK_ID = 5_005_060L;
    private static final Duration WAIT = Duration.ofSeconds(20);
    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");
    private static final JsonMapper JSON = new JsonMapper();

    @Autowired
    private OutboxWriter writer;

    @Autowired
    private TransactionalOperator transaction;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    private ProducerFactory<String, String> producerFactory;

    @Autowired
    private TraceContextCodec traceContextCodec;

    @Autowired
    private ConnectionFactory connectionFactory;

    @Autowired
    private MessagingProperties messagingProperties;

    @Autowired
    private ApplicationContext context;

    @Value("${spring.liquibase.url}")
    private String jdbcUrl;

    @Value("${spring.liquibase.user}")
    private String jdbcUser;

    @Value("${spring.liquibase.password}")
    private String jdbcPassword;

    private final List<OutboxRelay> relays = new ArrayList<>();

    /** A topic's public view in miniature. */
    record Probe(String label) { }

    /** Releases every relay's lock, so the next test starts with none held, and ends its thread. */
    @AfterEach
    void stopRelays() throws InterruptedException {
        for (OutboxRelay relay : relays) {
            stop(relay);
            relay.destroy();
        }
    }

    private static void stop(OutboxRelay relay) throws InterruptedException {
        CountDownLatch stopped = new CountDownLatch(1);
        relay.stop(stopped::countDown);
        assertThat(stopped.await(10, TimeUnit.SECONDS)).as("relay stopped").isTrue();
    }

    private OutboxRelay relay(String name, int batchSize, KafkaOperations<String, String> kafka) {
        return relay(LOCK_ID, name, batchSize, kafka, new SimpleMeterRegistry(), Clock.systemUTC());
    }

    /** A relay as the kit wires it, on its own lock session and meters, never started: the test runs its rounds. */
    private OutboxRelay relay(long lockId, String name, int batchSize, KafkaOperations<String, String> kafka,
            MeterRegistry registry, Clock clock) {
        OutboxStore store = new OutboxStore(databaseClient, transaction, outbox(), clock);
        RelayLock lock = new RelayLock(unpooled(connectionFactory), lockId,
                "{{service}}-outbox-relay-lock-" + name);
        MessagingProperties properties = new MessagingProperties(true, outbox(), new MessagingProperties.Relay(
                true, Duration.ofMillis(200), batchSize, lockId, Duration.ofDays(7), Duration.ofHours(1)), null);
        OutboxRelay relay = new OutboxRelay(store, lock, new OutboxSender(kafka, traceContextCodec),
                new OutboxMetrics(registry, clock), properties, clock);
        relays.add(relay);
        return relay;
    }

    /** {@code <service>.<entity>.v1}, created on the broker. */
    private static String topic(String entity) {
        String topic = "{{service}}." + entity + ".v1";
        ensureTopic(topic, true);
        return topic;
    }

    /** {@code elioo.messaging.outbox-table}: the service's own, or {@code platform.outbox_event} with tenancy. */
    private String outbox() {
        return messagingProperties.outboxTable();
    }

    /** One change, committed in its own transaction: with tenancy, the default tenant's. */
    private void write(String topic, UUID key, ChangeType change, long version) {
        writer.write(topic, key, change, version, new Probe("v" + version)).as(transaction::transactional)
                .contextWrite(defaultTenant()).block();
    }

    private long unpublished() {
        return testData.sql("SELECT count(*) AS n FROM " + outbox() + " WHERE published_at IS NULL")
                .map(row -> row.get("n", Long.class))
                .one().block();
    }

    private long rows() {
        return testData.sql("SELECT count(*) AS n FROM " + outbox())
                .map(row -> row.get("n", Long.class))
                .one().block();
    }

    /** Inserts one row with the times and headers given, as the writer would store it; returns its seq. */
    private long insert(String topic, Map<String, String> headers, Instant createdAt, Instant publishedAt) {
        DatabaseClient.GenericExecuteSpec spec = testData.sql("INSERT INTO " + outbox()
                        + " (id, topic, event_key, headers, payload, created_at, published_at)"
                        + " VALUES (:id, :topic, :key, CAST(:headers AS jsonb), CAST(:payload AS jsonb),"
                        + " :createdAt, :publishedAt) RETURNING seq")
                .bind("id", Ids.newId())
                .bind("topic", topic)
                .bind("key", Ids.newId().toString())
                .bind("headers", JSON.writeValueAsString(headers))
                .bind("payload", "{\"version\": 1}")
                .bind("createdAt", OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC));
        spec = publishedAt == null ? spec.bindNull("publishedAt", OffsetDateTime.class)
                : spec.bind("publishedAt", OffsetDateTime.ofInstant(publishedAt, ZoneOffset.UTC));
        return spec.map(row -> row.get("seq", Long.class)).one().block();
    }

    private static List<RoundResult> roundsUntilDrained(OutboxRelay relay) {
        List<RoundResult> results = new ArrayList<>();
        for (int round = 0; round < 20; round++) {
            RoundResult result = relay.round().block();
            results.add(result);
            if (result.read() == 0) {
                return results;
            }
        }
        throw new AssertionError("the outbox was not drained in 20 rounds: " + results);
    }

    private static long versionOf(ConsumerRecord<String, String> record) {
        return JSON.readTree(record.value()).path("version").asLong();
    }

    /** The versions of {@code key}'s records, in the order the topic holds them. */
    private static List<Long> versionsOf(List<ConsumerRecord<String, String>> records, UUID key) {
        return records.stream().filter(record -> record.key().equals(eventKey(key)))
                .map(OutboxRelayIntegrationTest::versionOf).toList();
    }

    private static String header(ConsumerRecord<String, String> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    /** {@code real}, with its {@code send(ProducerRecord)} replaced; every other call goes to it. */
    @SuppressWarnings("unchecked")
    private static KafkaOperations<String, String> intercepting(KafkaOperations<String, String> real,
            Function<ProducerRecord<String, String>, CompletableFuture<SendResult<String, String>>> send) {
        return (KafkaOperations<String, String>) Proxy.newProxyInstance(KafkaOperations.class.getClassLoader(),
                new Class<?>[] {KafkaOperations.class}, (proxy, method, args) -> {
                    if ("send".equals(method.getName()) && args != null && args.length == 1
                            && args[0] instanceof ProducerRecord<?, ?> record) {
                        return send.apply((ProducerRecord<String, String>) record);
                    }
                    try {
                        return method.invoke(real, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    @Test
    @DisplayName("per key, the records arrive in commit order, across rounds smaller than the backlog")
    void sendsInCommitOrderPerKey() {
        String topic = topic("relay-order");
        UUID k = Ids.newId();
        UUID l = Ids.newId();
        for (long version = 1; version <= 5; version++) {
            write(topic, k, version == 1 ? ChangeType.CREATED : ChangeType.UPDATED, version);
            write(topic, l, version == 1 ? ChangeType.CREATED : ChangeType.UPDATED, version);
        }

        List<RoundResult> results = roundsUntilDrained(relay("a", 3, kafkaTemplate));

        assertThat(results).allSatisfy(result -> {
            assertThat(result.leader()).isTrue();
            assertThat(result.failed()).isFalse();
            assertThat(result.sent()).isEqualTo(result.read());
        });
        assertThat(results.stream().mapToInt(RoundResult::sent).sum()).isEqualTo(10);
        List<ConsumerRecord<String, String>> records = consumeAll(topic, 10, WAIT);
        assertThat(records).hasSize(10);
        assertThat(versionsOf(records, k)).containsExactly(1L, 2L, 3L, 4L, 5L);
        assertThat(versionsOf(records, l)).containsExactly(1L, 2L, 3L, 4L, 5L);
        assertThat(unpublished()).isZero();
    }

    @Test
    @DisplayName("DELETED goes out as the event, then the tombstone: the key with a null value; the CloudEvents headers are the row's")
    void deletedSendsTheEventThenItsTombstone() {
        String topic = topic("relay-delete");
        UUID key = Ids.newId();
        write(topic, key, ChangeType.DELETED, 2);

        assertThat(relay("a", 500, kafkaTemplate).round().block()).isEqualTo(new RoundResult(true, 2, 2, false));

        List<ConsumerRecord<String, String>> records = consumeAll(topic, 2, WAIT);
        assertThat(records).hasSize(2);
        assertThat(JSON.readTree(records.get(0).value()).path("change").asString()).isEqualTo("DELETED");
        assertThat(header(records.get(0), CloudEventHeaders.SPEC_VERSION)).isEqualTo("1.0");
        assertThat(header(records.get(0), CloudEventHeaders.TYPE)).isEqualTo("{{service}}.relay-delete.DELETED");
        assertThat(header(records.get(0), CloudEventHeaders.CONTENT_TYPE)).isEqualTo("application/json");
        assertThat(records.get(1).key()).isEqualTo(eventKey(key));
        assertThat(records.get(1).value()).isNull();
        assertThat(header(records.get(1), CloudEventHeaders.ID)).isNotEqualTo(header(records.get(0), CloudEventHeaders.ID));
    }

    @Test
    @DisplayName("of two relays on one database, only the leader sends: each row once, the other's rounds are leader=false")
    void onlyTheLeaderSends() {
        String topic = topic("relay-leader");
        for (int i = 0; i < 6; i++) {
            write(topic, Ids.newId(), ChangeType.CREATED, 1);
        }
        List<String> sentByA = new CopyOnWriteArrayList<>();
        List<String> sentByB = new CopyOnWriteArrayList<>();
        SimpleMeterRegistry metersA = new SimpleMeterRegistry();
        SimpleMeterRegistry metersB = new SimpleMeterRegistry();
        OutboxRelay a = relay(LOCK_ID, "a", 500, intercepting(kafkaTemplate, record -> {
            sentByA.add(record.key());
            return kafkaTemplate.send(record);
        }), metersA, Clock.systemUTC());
        OutboxRelay b = relay(LOCK_ID, "b", 500, intercepting(kafkaTemplate, record -> {
            sentByB.add(record.key());
            return kafkaTemplate.send(record);
        }), metersB, Clock.systemUTC());

        List<RoundResult> roundsOfA = new ArrayList<>();
        List<RoundResult> roundsOfB = new ArrayList<>();
        for (int round = 0; round < 10; round++) {
            roundsOfA.add(a.round().block());
            roundsOfB.add(b.round().block());
        }

        assertThat(roundsOfA).allSatisfy(result -> assertThat(result.leader()).isTrue());
        assertThat(roundsOfA.get(0)).isEqualTo(new RoundResult(true, 6, 6, false));
        assertThat(roundsOfB).containsOnly(new RoundResult(false, 0, 0, false));
        assertThat(sentByA).hasSize(6).doesNotHaveDuplicates();
        assertThat(sentByB).isEmpty();
        assertThat(consumeAll(topic, 6, WAIT)).hasSize(6);
        assertThat(metersA.get("elioo.outbox.relay.leader").gauge().value()).isEqualTo(1.0);
        assertThat(metersB.get("elioo.outbox.relay.leader").gauge().value()).isZero();
    }

    @Test
    @DisplayName("once the leader stops, the follower's next round leads and sends what is left")
    void followerTakesOverWhenTheLeaderStops() throws InterruptedException {
        String topic = topic("relay-takeover");
        UUID key = Ids.newId();
        OutboxRelay a = relay("a", 500, kafkaTemplate);
        OutboxRelay b = relay("b", 500, kafkaTemplate);
        write(topic, key, ChangeType.CREATED, 1);
        assertThat(a.round().block()).isEqualTo(new RoundResult(true, 1, 1, false));
        assertThat(b.round().block()).isEqualTo(new RoundResult(false, 0, 0, false));

        stop(a);
        write(topic, key, ChangeType.UPDATED, 2);

        assertThat(b.round().block()).isEqualTo(new RoundResult(true, 1, 1, false));
        assertThat(versionsOf(consumeAll(topic, 2, WAIT), key)).containsExactly(1L, 2L);
        assertThat(unpublished()).isZero();
    }

    @Test
    @DisplayName("a send failing mid-batch marks only the rows before it; the next round sends the rest, so each key ends on its highest version")
    void sendFailingMidBatchMarksOnlyThePrefix() {
        String topic = topic("relay-prefix");
        UUID k = Ids.newId();
        UUID l = Ids.newId();
        write(topic, k, ChangeType.CREATED, 1);
        write(topic, l, ChangeType.CREATED, 1);
        write(topic, k, ChangeType.UPDATED, 2);
        write(topic, l, ChangeType.UPDATED, 2);
        write(topic, k, ChangeType.UPDATED, 3);
        AtomicInteger sends = new AtomicInteger();
        // The 3rd send of the first batch fails after the 4th and 5th were issued, as a broker's refusal would.
        KafkaOperations<String, String> thirdFails = intercepting(kafkaTemplate, record -> {
            if (sends.incrementAndGet() != 3) {
                return kafkaTemplate.send(record);
            }
            CompletableFuture<SendResult<String, String>> refused = new CompletableFuture<>();
            CompletableFuture.delayedExecutor(300, TimeUnit.MILLISECONDS)
                    .execute(() -> refused.completeExceptionally(new KafkaException("refused by the test")));
            return refused;
        });
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        OutboxRelay relay = relay(LOCK_ID, "a", 500, thirdFails, meters, Clock.systemUTC());

        assertThat(relay.round().block()).isEqualTo(new RoundResult(true, 5, 2, true));
        assertThat(sends.get()).as("every send of the batch was issued").isEqualTo(5);
        assertThat(unpublished()).isEqualTo(3);
        assertThat(meters.get("elioo.outbox.send.failures").counter().count()).isEqualTo(1.0);

        assertThat(relay.round().block()).isEqualTo(new RoundResult(true, 3, 3, false));

        List<ConsumerRecord<String, String>> records = consumeAll(topic, 7, WAIT);
        List<Long> ofK = versionsOf(records, k);
        List<Long> ofL = versionsOf(records, l);
        assertThat(ofK.get(ofK.size() - 1)).isEqualTo(3L);
        assertThat(ofL.get(ofL.size() - 1)).isEqualTo(2L);
        assertThat(unpublished()).isZero();
    }

    /** The seq of {@code key}'s one outbox row. */
    private long seqOf(UUID key) {
        return testData.sql("SELECT seq FROM " + outbox() + " WHERE event_key = :key")
                .bind("key", eventKey(key))
                .map(row -> row.get("seq", Long.class))
                .one().block();
    }

    @Test
    @DisplayName("a row Kafka keeps refusing logs one WARN naming its topic and seq, not one a round; the next stuck row warns again")
    void aStuckRowWarnsOnce() {
        String topic = topic("relay-stuck");
        UUID k = Ids.newId();
        UUID l = Ids.newId();
        write(topic, k, ChangeType.CREATED, 1);
        write(topic, l, ChangeType.CREATED, 1);
        AtomicReference<String> refusedKey = new AtomicReference<>(eventKey(k));
        KafkaOperations<String, String> refusingOne = intercepting(kafkaTemplate, record ->
                record.key().equals(refusedKey.get())
                        ? CompletableFuture.failedFuture(new KafkaException("refused by the test"))
                        : kafkaTemplate.send(record));
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        OutboxRelay relay = relay(LOCK_ID, "a", 500, refusingOne, meters, Clock.systemUTC());
        Logger relayLog = (Logger) LoggerFactory.getLogger(OutboxRelay.class);
        ListAppender<ILoggingEvent> logged = new ListAppender<>();
        logged.start();
        relayLog.addAppender(logged);
        try {
            for (int round = 0; round < 5; round++) {
                assertThat(relay.round().block()).isEqualTo(new RoundResult(true, 2, 0, true));
            }
            assertThat(meters.get("elioo.outbox.send.failures").counter().count()).as("every failed send counted")
                    .isEqualTo(5.0);
            assertThat(warnings(logged)).singleElement().asString()
                    .contains("topic=" + topic, "seq=" + seqOf(k));

            refusedKey.set(eventKey(l));
            assertThat(relay.round().block()).isEqualTo(new RoundResult(true, 2, 1, true));
            assertThat(relay.round().block()).isEqualTo(new RoundResult(true, 1, 0, true));
            assertThat(warnings(logged)).hasSize(2).last().asString().contains("seq=" + seqOf(l));

            refusedKey.set(null);
            assertThat(relay.round().block()).isEqualTo(new RoundResult(true, 1, 1, false));
            assertThat(warnings(logged)).hasSize(2);
            assertThat(logged.list).anySatisfy(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.INFO);
                assertThat(event.getFormattedMessage()).contains("Outbox sends work again");
            });
        } finally {
            relayLog.detachAppender(logged);
        }
        assertThat(unpublished()).isZero();
    }

    private static List<String> warnings(ListAppender<ILoggingEvent> logged) {
        return logged.list.stream().filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage).toList();
    }

    /** The sessions on the test database that hold a transaction open while idle, seen from a session of its own. */
    private long sessionsIdleInTransaction() {
        try (Connection probe = DriverManager.getConnection(jdbcUrl, jdbcUser, jdbcPassword);
             PreparedStatement statement = probe.prepareStatement("SELECT count(*) FROM pg_stat_activity"
                     + " WHERE datname = current_database() AND state LIKE 'idle in transaction%'");
             ResultSet result = statement.executeQuery()) {
            result.next();
            return result.getLong(1);
        } catch (SQLException e) {
            throw new IllegalStateException("could not read pg_stat_activity", e);
        }
    }

    @Test
    @DisplayName("no transaction is open on the database while the sends run")
    void noTransactionDuringSends() throws SQLException {
        // The probe sees an open transaction when there is one.
        try (Connection open = DriverManager.getConnection(jdbcUrl, jdbcUser, jdbcPassword)) {
            open.setAutoCommit(false);
            open.createStatement().execute("SELECT 1");
            assertThat(sessionsIdleInTransaction()).isEqualTo(1);
            open.rollback();
        }
        String topic = topic("relay-notx");
        for (int i = 0; i < 3; i++) {
            write(topic, Ids.newId(), ChangeType.CREATED, 1);
        }
        List<Long> seenDuringSends = new CopyOnWriteArrayList<>();
        OutboxRelay relay = relay("a", 500, intercepting(kafkaTemplate, record -> {
            seenDuringSends.add(sessionsIdleInTransaction());
            return kafkaTemplate.send(record);
        }));

        assertThat(relay.round().block()).isEqualTo(new RoundResult(true, 3, 3, false));

        assertThat(seenDuringSends).hasSize(3).containsOnly(0L);
    }

    /** Records the thread each send is issued on. Kafka builds it by its class name. */
    public static class ThreadRecorder implements ProducerInterceptor<String, String> {

        static final List<String> THREADS = new CopyOnWriteArrayList<>();

        @Override
        public ProducerRecord<String, String> onSend(ProducerRecord<String, String> record) {
            THREADS.add(Thread.currentThread().getName());
            return record;
        }

        @Override
        public void onAcknowledgement(RecordMetadata metadata, Exception exception) {
            // nothing to record
        }

        @Override
        public void close() {
            // nothing to close
        }

        @Override
        public void configure(Map<String, ?> configs) {
            // nothing to configure
        }
    }

    @Test
    @DisplayName("every send is issued on the relay's own thread, never on a Reactor or Netty thread")
    void sendsNeverOnAReactorThread() {
        String topic = topic("relay-thread");
        for (int i = 0; i < 3; i++) {
            write(topic, Ids.newId(), ChangeType.CREATED, 1);
        }
        ThreadRecorder.THREADS.clear();
        DefaultKafkaProducerFactory<String, String> recording = (DefaultKafkaProducerFactory<String, String>)
                ((DefaultKafkaProducerFactory<String, String>) producerFactory).copyWithConfigurationOverride(
                        Map.of(ProducerConfig.INTERCEPTOR_CLASSES_CONFIG, ThreadRecorder.class.getName()));
        try {
            assertThat(relay("a", 500, new KafkaTemplate<>(recording)).round().block())
                    .isEqualTo(new RoundResult(true, 3, 3, false));
        } finally {
            recording.destroy();
        }

        assertThat(ThreadRecorder.THREADS).hasSize(3)
                .allSatisfy(thread -> assertThat(thread).startsWith(OutboxRelay.THREAD_NAME));
    }

    @Test
    @DisplayName("the producer span's parent is the row's stored context: the record continues its trace and carries its userId baggage")
    void producerSpanContinuesTheStoredTrace() {
        String topic = topic("relay-trace");
        String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
        String spanId = "00f067aa0ba902b7";
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(CloudEventHeaders.SPEC_VERSION, "1.0");
        headers.put(CloudEventHeaders.ID, Ids.newId().toString());
        headers.put(CloudEventHeaders.TYPE, "{{service}}.relay-trace.CREATED");
        headers.put(CloudEventHeaders.CONTENT_TYPE, "application/json");
        headers.put(CloudEventHeaders.TRACEPARENT, "00-" + traceId + "-" + spanId + "-01");
        headers.put(CloudEventHeaders.BAGGAGE, "userId=u-42");
        insert(topic, headers, Instant.now(), null);

        assertThat(relay("a", 500, kafkaTemplate).round().block()).isEqualTo(new RoundResult(true, 1, 1, false));

        ConsumerRecord<String, String> record = consumeAll(topic, 1, WAIT).get(0);
        String traceparent = header(record, CloudEventHeaders.TRACEPARENT);
        assertThat(traceparent).startsWith("00-" + traceId + "-").doesNotContain(spanId);
        assertThat(header(record, CloudEventHeaders.BAGGAGE)).contains("userId=u-42");
        assertThat(header(record, CloudEventHeaders.ID)).isEqualTo(headers.get(CloudEventHeaders.ID));
    }

    @Test
    @DisplayName("stopping lets the round in flight finish: what it sent is marked, and no transaction is left open")
    void stopLetsTheRoundInFlightFinish() throws InterruptedException {
        String topic = topic("relay-stop");
        for (int i = 0; i < 3; i++) {
            write(topic, Ids.newId(), ChangeType.CREATED, 1);
        }
        CountDownLatch sending = new CountDownLatch(1);
        // Each acknowledgement comes a second late, so the stop lands while the round waits for them.
        OutboxRelay relay = relay("a", 500, intercepting(kafkaTemplate, record -> {
            sending.countDown();
            return kafkaTemplate.send(record).thenApplyAsync(result -> result,
                    CompletableFuture.delayedExecutor(1, TimeUnit.SECONDS));
        }));
        relay.start();
        assertThat(sending.await(10, TimeUnit.SECONDS)).as("the round is sending").isTrue();

        stop(relay);

        assertThat(relay.isRunning()).isFalse();
        assertThat(unpublished()).isZero();
        assertThat(sessionsIdleInTransaction()).isZero();
    }

    @Test
    @DisplayName("a stop never releases the lock while a send of its own is unsettled: no other relay leads until it settles")
    void stopNeverReleasesTheLockWhileASendIsUnsettled() throws InterruptedException {
        String topic = topic("relay-stop-pending");
        write(topic, Ids.newId(), ChangeType.CREATED, 1);
        CountDownLatch sending = new CountDownLatch(1);
        CompletableFuture<Void> settle = new CompletableFuture<>();
        // A's acknowledgement waits for the test, longer than a stop used to wait (10 s).
        OutboxRelay a = relay("a", 500, intercepting(kafkaTemplate, record -> {
            sending.countDown();
            return kafkaTemplate.send(record).thenCombine(settle, (result, settled) -> result);
        }));
        OutboxRelay b = relay("b", 500, kafkaTemplate);
        a.start();
        assertThat(sending.await(10, TimeUnit.SECONDS)).as("A is sending").isTrue();

        CountDownLatch stopped = new CountDownLatch(1);
        a.stop(stopped::countDown);

        await().during(Duration.ofSeconds(12)).atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(500))
                .until(() -> !b.round().block().leader());
        assertThat(stopped.getCount()).as("A still stopping").isEqualTo(1);

        settle.complete(null);

        assertThat(stopped.await(15, TimeUnit.SECONDS)).as("A stopped once its send settled").isTrue();
        assertThat(b.round().block().leader()).isTrue();
        assertThat(unpublished()).as("A marked what it sent").isZero();
    }

    @Test
    @DisplayName("a leader's round counts the backlog for its gauges; a follower's does not")
    void leaderRoundsRefreshTheBacklog() {
        String topic = topic("relay-gauge");
        write(topic, Ids.newId(), ChangeType.CREATED, 1);
        write(topic, Ids.newId(), ChangeType.CREATED, 1);
        KafkaOperations<String, String> refusing = intercepting(kafkaTemplate,
                record -> CompletableFuture.failedFuture(new KafkaException("refused by the test")));
        SimpleMeterRegistry metersA = new SimpleMeterRegistry();
        SimpleMeterRegistry metersB = new SimpleMeterRegistry();
        OutboxRelay a = relay(LOCK_ID, "a", 500, refusing, metersA, Clock.systemUTC());
        OutboxRelay b = relay(LOCK_ID, "b", 500, refusing, metersB, Clock.systemUTC());

        assertThat(a.round().block()).isEqualTo(new RoundResult(true, 2, 0, true));
        assertThat(b.round().block().leader()).isFalse();

        assertThat(metersA.get("elioo.outbox.backlog").gauge().value()).isEqualTo(2.0);
        assertThat(metersA.get("elioo.outbox.oldest.age").gauge().value()).isGreaterThanOrEqualTo(0.0);
        assertThat(metersB.get("elioo.outbox.backlog").gauge().value()).isZero();
    }

    @Test
    @DisplayName("housekeeping deletes rows published before the retention and keeps recent and unpublished ones")
    void housekeepingDeletesOnlyOldPublishedRows() {
        String topic = "{{service}}.relay-housekeeping.v1";
        Map<String, String> headers = Map.of(CloudEventHeaders.TYPE, "{{service}}.relay-housekeeping.CREATED");
        insert(topic, headers, NOW.minus(Duration.ofDays(9)), NOW.minus(Duration.ofDays(8)));
        long recent = insert(topic, headers, NOW.minus(Duration.ofDays(9)), NOW.minus(Duration.ofDays(6)));
        long waiting = insert(topic, headers, NOW.minus(Duration.ofDays(9)), null);
        OutboxRelay relay = relay(LOCK_ID, "a", 500, kafkaTemplate, new SimpleMeterRegistry(),
                Clock.fixed(NOW, ZoneOffset.UTC));

        assertThat(relay.housekeeping().block()).isEqualTo(1L);

        List<Long> left = testData.sql("SELECT seq FROM " + outbox() + " ORDER BY seq")
                .map(row -> row.get("seq", Long.class))
                .all().collectList().block();
        assertThat(left).containsExactly(recent, waiting);
    }

    /** Every send refused at once, as Kafka refuses one it has no metadata for. */
    private KafkaOperations<String, String> refusing() {
        return intercepting(kafkaTemplate,
                record -> CompletableFuture.failedFuture(new KafkaException("refused by the test")));
    }

    /** A clock the test moves on. */
    private static final class MovingClock extends Clock {

        private volatile Instant now;

        MovingClock(Instant start) {
            this.now = start;
        }

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /** Ends relay {@code name}'s lock session from a test session, as a DBA or a failover would. */
    private void terminateLockSessionOf(String name) {
        List<Boolean> ended = testData.sql("SELECT pg_terminate_backend(pid, 5000) AS done FROM pg_stat_activity"
                        + " WHERE application_name = :name")
                .bind("name", "{{service}}-outbox-relay-lock-" + name)
                .map(row -> row.get("done", Boolean.class))
                .all().collectList().block();
        assertThat(ended).containsExactly(true);
    }

    private static double gauge(SimpleMeterRegistry meters, String name) {
        return meters.get(name).gauge().value();
    }

    @Test
    @DisplayName("the backlog gauges report the rows waiting and the oldest one's age; the leader's rounds and housekeeping refresh them")
    void backlogGaugesReportRowsAndAge() {
        String topic = "{{service}}.relay-backlog.v1";
        Map<String, String> headers = Map.of(CloudEventHeaders.TYPE, "{{service}}.relay-backlog.CREATED");
        insert(topic, headers, NOW.minusSeconds(600), NOW.minusSeconds(500));   // older, but sent
        insert(topic, headers, NOW.minusSeconds(90), null);
        insert(topic, headers, NOW.minusSeconds(30), null);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        OutboxRelay relay = relay(LOCK_ID, "a", 500, refusing(), meters, Clock.fixed(NOW, ZoneOffset.UTC));
        assertThat(gauge(meters, "elioo.outbox.backlog")).isZero();

        assertThat(relay.round().block()).isEqualTo(new RoundResult(true, 2, 0, true));

        assertThat(gauge(meters, "elioo.outbox.backlog")).isEqualTo(2.0);
        assertThat(gauge(meters, "elioo.outbox.oldest.age")).isEqualTo(90.0);

        insert(topic, headers, NOW.minusSeconds(120), null);
        relay.housekeeping().block();

        assertThat(gauge(meters, "elioo.outbox.backlog")).isEqualTo(3.0);
        assertThat(gauge(meters, "elioo.outbox.oldest.age")).isEqualTo(120.0);
        assertThat(rows()).isEqualTo(4);
    }

    @Test
    @DisplayName("only the leader reports the backlog: a follower, and a relay that lost the lock, report no rows and an age that does not grow")
    void onlyTheLeaderReportsTheBacklog() {
        String topic = "{{service}}.relay-backlog-leader.v1";
        Map<String, String> headers = Map.of(CloudEventHeaders.TYPE, "{{service}}.relay-backlog-leader.CREATED");
        insert(topic, headers, NOW.minusSeconds(60), null);
        insert(topic, headers, NOW.minusSeconds(30), null);
        MovingClock clock = new MovingClock(NOW);
        SimpleMeterRegistry metersA = new SimpleMeterRegistry();
        SimpleMeterRegistry metersB = new SimpleMeterRegistry();
        OutboxRelay a = relay(LOCK_ID, "a", 500, refusing(), metersA, clock);
        OutboxRelay b = relay(LOCK_ID, "b", 500, refusing(), metersB, clock);

        assertThat(a.round().block().leader()).isTrue();
        assertThat(b.round().block().leader()).isFalse();
        b.housekeeping().block();   // the follower's own count is not reported
        clock.advance(Duration.ofHours(1));

        assertThat(gauge(metersA, "elioo.outbox.backlog")).isEqualTo(2.0);
        assertThat(gauge(metersA, "elioo.outbox.oldest.age")).isEqualTo(3660.0);
        assertThat(gauge(metersB, "elioo.outbox.backlog")).isZero();
        assertThat(gauge(metersB, "elioo.outbox.oldest.age")).isZero();

        // A loses the lock: its session ends, and B takes the lock on its next round.
        terminateLockSessionOf("a");
        assertThat(b.round().block().leader()).isTrue();
        assertThat(a.round().block().leader()).isFalse();
        a.housekeeping().block();
        clock.advance(Duration.ofHours(1));

        assertThat(gauge(metersA, "elioo.outbox.backlog")).isZero();
        assertThat(gauge(metersA, "elioo.outbox.oldest.age")).isZero();
        assertThat(gauge(metersB, "elioo.outbox.backlog")).isEqualTo(2.0);
        assertThat(gauge(metersB, "elioo.outbox.oldest.age")).isEqualTo(7260.0);
    }

    @Test
    @DisplayName("with elioo.messaging.relay.enabled=false there is no relay in the context")
    void noRelayWhenSwitchedOff() {
        assertThat(context.getBeanProvider(OutboxRelay.class).getIfAvailable()).isNull();
        assertThat(context.getBeanProvider(RelayLock.class).getIfAvailable()).isNull();
        assertThat(context.getBeanProvider(OutboxStore.class).getIfAvailable()).isNull();
        assertThat(context.getBeanProvider(OutboxRelays.class).getIfAvailable()).isNull();
        assertThat(context.getBean(OutboxWriter.class)).isNotNull();
    }

    @Test
    @DisplayName("a run that republishes a topic does not start the relay")
    void notStartedWhenRepublishing() {
        OutboxStore store = new OutboxStore(databaseClient, transaction, outbox(), Clock.systemUTC());
        RelayLock lock = new RelayLock(unpooled(connectionFactory), LOCK_ID, "unused");
        MessagingProperties republishing = new MessagingProperties(true, outbox(),
                new MessagingProperties.Relay(true, Duration.ofMillis(200), 500, null, Duration.ofDays(7),
                        Duration.ofHours(1)), "{{service}}.probe.v1");
        OutboxRelay relay = new OutboxRelay(store, lock, new OutboxSender(kafkaTemplate, traceContextCodec),
                new OutboxMetrics(new SimpleMeterRegistry(), Clock.systemUTC()), republishing, Clock.systemUTC());

        assertThat(relay.isAutoStartup()).isFalse();
        assertThat(relay.isRunning()).isFalse();
    }

    /**
     * The relay as the kit wires it, running in the service's context: one {@link OutboxRelay}, or with tenancy one per
     * database in {@link OutboxRelays} (P51).
     */
    @Nested
    @DisplayName("switched on in the service's context")
    @TestPropertySource(properties = "elioo.messaging.relay.enabled=true")
    @DirtiesContext
    class Wired {

        @Autowired
        private ObjectProvider<OutboxRelay> wiredRelay;

        @Autowired
        private ObjectProvider<OutboxRelays> wiredRelays;

        @Autowired
        private OutboxWriter wiredWriter;

        @Autowired
        private TransactionalOperator wiredTransaction;

        @Autowired
        private ProducerFactory<String, String> wiredProducerFactory;

        @Autowired
        private MessagingProperties wiredProperties;

        private long wiredUnpublished() {
            return testData.sql("SELECT count(*) AS n FROM " + wiredProperties.outboxTable()
                            + " WHERE published_at IS NULL")
                    .map(row -> row.get("n", Long.class))
                    .one().block();
        }

        private boolean wiredRelayRunning() {
            OutboxRelays perDatabase = wiredRelays.getIfAvailable();
            return perDatabase == null ? wiredRelay.getObject().isRunning() : perDatabase.isRunning();
        }

        @Test
        @DisplayName("the producer starts with messaging.properties' timeouts, and the running relay sends a written event")
        void producerStartsWithTheKitTimeouts() {
            Map<String, Object> config = wiredProducerFactory.getConfigurationProperties();
            assertThat(String.valueOf(config.get(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG))).isEqualTo("20000");
            assertThat(String.valueOf(config.get(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG))).isEqualTo("30000");
            assertThat(String.valueOf(config.get(ProducerConfig.MAX_BLOCK_MS_CONFIG))).isEqualTo("5000");
            assertThat(String.valueOf(config.get(ProducerConfig.ACKS_CONFIG))).isEqualTo("all");
            assertThat(String.valueOf(config.get(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG))).isEqualTo("true");
            assertThat(wiredRelayRunning()).isTrue();
            String topic = topic("relay-wired");
            UUID key = Ids.newId();

            wiredWriter.write(topic, key, ChangeType.CREATED, 1, new Probe("wired"))
                    .as(wiredTransaction::transactional).contextWrite(defaultTenant()).block();

            List<ConsumerRecord<String, String>> records = consumeAll(topic, 1, WAIT);
            assertThat(records).hasSize(1);
            assertThat(records.get(0).key()).isEqualTo(eventKey(key));
            await().atMost(WAIT).until(() -> wiredUnpublished() == 0);
        }
    }
}

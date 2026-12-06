package com.elioo.audit.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import com.elioo.audit.AuditDatabase;
import com.elioo.audit.chain.ChainHash;
import com.elioo.audit.chain.ChainRow;
import com.elioo.audit.ingest.IncomingAuditEvent;
import com.elioo.audit.store.AuditEventStore.Outcome;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The append path against the real schema, as the runtime user (so its grants are what is exercised),
 * through a Spring proxy (so {@code @Transactional} is what rolls a refused append back).
 */
@DisplayName("AuditEventStore")
class AuditEventStoreIntegrationTest {

    private static final String STREAM = "appointment.audit.v1:0";
    /** Nanoseconds that round up: stored rounded rather than truncated, the hash would not verify. */
    private static final Instant NOW = Instant.parse("2026-12-06T10:15:30.987654999Z");
    private static final Instant OCCURRED = Instant.parse("2026-12-06T10:15:29.500000Z");
    /** Reads a fraction as a BigDecimal, so a long decimal keeps every digit both ways. */
    private static final JsonMapper DECIMALS = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    private static AnnotationConfigApplicationContext context;
    private static AuditEventStore store;
    private static JdbcClient db;
    private static GatedDataSource dataSource;

    @BeforeAll
    static void startContext() {
        context = new AnnotationConfigApplicationContext(StoreContext.class);
        store = context.getBean(AuditEventStore.class);
        db = context.getBean(JdbcClient.class);
        dataSource = context.getBean(GatedDataSource.class);
    }

    @AfterAll
    static void closeContext() {
        context.close();
    }

    @AfterEach
    void clearAsOwner() throws SQLException {
        // The runtime user cannot delete an audit row, which is the point; the owner clears up.
        try (Connection owner = AuditDatabase.asOwner(); Statement statement = owner.createStatement()) {
            statement.executeUpdate("TRUNCATE audit.audit_event, audit.audit_dedupe, audit.stream_head");
        }
    }

    @Test
    @DisplayName("the first row of a stream chains to the genesis hash and starts the head at 1")
    void firstRowChainsToGenesis() {
        Outcome outcome = store.append(STREAM, event(OCCURRED, changes("{\"status\": {\"before\": null, \"after\": \"BOOKED\"}}")));

        List<StoredRow> rows = rows(STREAM);
        assertThat(outcome).isEqualTo(Outcome.STORED);
        assertThat(rows).hasSize(1);
        StoredRow first = rows.getFirst();
        assertThat(first.row().seq()).isEqualTo(1);
        assertThat(first.prevHash()).isEqualTo(ChainHash.GENESIS);
        assertThat(first.hash()).isEqualTo(ChainHash.next(ChainHash.GENESIS, first.row()));
        assertThat(first.row().receivedAt()).isEqualTo(Instant.parse("2026-12-06T10:15:30.987654Z"));
        assertThat(head(STREAM)).isEqualTo(new Head(1, first.hash()));
    }

    @Test
    @DisplayName("the second row chains to the first: its prev_hash, seq 2, the head at 2")
    void secondRowChainsToFirst() {
        store.append(STREAM, event(OCCURRED, changes("{\"status\": {\"before\": null, \"after\": \"BOOKED\"}}")));
        store.append(STREAM, event(OCCURRED.plusSeconds(1),
                changes("{\"status\": {\"before\": \"BOOKED\", \"after\": \"CANCELLED\"}}")));

        List<StoredRow> rows = rows(STREAM);
        assertThat(rows).hasSize(2);
        StoredRow second = rows.get(1);
        assertThat(second.row().seq()).isEqualTo(2);
        assertThat(second.prevHash()).isEqualTo(rows.getFirst().hash());
        assertThat(second.hash()).isEqualTo(ChainHash.next(rows.getFirst().hash(), second.row()));
        assertThat(head(STREAM)).isEqualTo(new Head(2, second.hash()));
    }

    @Test
    @DisplayName("an audit id delivered twice is stored once")
    void duplicateStoredOnce() {
        IncomingAuditEvent event = event(OCCURRED, changes("{}"));

        Outcome first = store.append(STREAM, event);
        Outcome second = store.append(STREAM, event);

        assertThat(first).isEqualTo(Outcome.STORED);
        assertThat(second).isEqualTo(Outcome.DUPLICATE);
        assertThat(rows(STREAM)).hasSize(1);
        assertThat(head(STREAM).lastSeq()).isEqualTo(1);
    }

    @Test
    @DisplayName("of two writers that read the same head, the second is refused by the head's guard; the chain stays one line")
    void secondWriterRefusedByStreamHead() throws Exception {
        store.append(STREAM, event(OCCURRED, changes("{}")));
        String firstHash = head(STREAM).lastHash();
        // Different occurred_at, so the two seq-2 rows do not collide on the primary key: the only thing
        // that can refuse the second writer is the head's "where last_hash = ?".
        IncomingAuditEvent a = event(OCCURRED.plusSeconds(1), changes("{}"));
        IncomingAuditEvent b = event(OCCURRED.plusSeconds(2), changes("{}"));
        // Both transactions read the head and insert their row before either moves the head.
        dataSource.holdHeadUpdates(new CyclicBarrier(2));
        List<Future<Outcome>> results = new ArrayList<>();
        ExecutorService writers = Executors.newFixedThreadPool(2);
        try {
            results.add(writers.submit(() -> store.append(STREAM, a)));
            results.add(writers.submit(() -> store.append(STREAM, b)));
            writers.shutdown();
            assertThat(writers.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        } finally {
            writers.shutdownNow();
            dataSource.holdHeadUpdates(null);
        }

        List<Outcome> stored = new ArrayList<>();
        List<Throwable> refused = new ArrayList<>();
        IncomingAuditEvent loser = null;
        for (int i = 0; i < 2; i++) {
            try {
                stored.add(results.get(i).get());
            } catch (ExecutionException e) {
                refused.add(e.getCause());
                loser = i == 0 ? a : b;
            }
        }
        assertThat(stored).containsExactly(Outcome.STORED);
        assertThat(refused).singleElement().isExactlyInstanceOf(StreamForkedException.class);
        List<StoredRow> rows = rows(STREAM);
        assertThat(rows).extracting(r -> r.row().seq()).containsExactly(1L, 2L);
        assertThat(rows.get(1).prevHash()).isEqualTo(firstHash);
        assertThat(head(STREAM)).isEqualTo(new Head(2, rows.get(1).hash()));
        assertThat(rows.get(1).row().auditId()).isNotEqualTo(loser.auditId());
        // Rolled back whole, dedupe row included: the retry reads the new head and stores it third.
        assertThat(store.append(STREAM, loser)).isEqualTo(Outcome.STORED);
        List<StoredRow> after = rows(STREAM);
        assertThat(after).hasSize(3);
        assertThat(after.get(2).prevHash()).isEqualTo(after.get(1).hash());
        assertThat(after.get(2).row().auditId()).isEqualTo(loser.auditId());
    }

    @Test
    @DisplayName("a time with nanoseconds is truncated before hashing and storing, so the row read back verifies")
    void nanosecondTimeVerifiesAfterRoundTrip() {
        Instant withNanos = Instant.parse("2026-12-06T10:15:29.123456789Z");

        store.append(STREAM, event(withNanos, changes("{}")));

        StoredRow row = rows(STREAM).getFirst();
        assertThat(row.row().occurredAt()).isEqualTo(Instant.parse("2026-12-06T10:15:29.123456Z"));
        assertThat(ChainHash.next(row.prevHash(), row.row())).isEqualTo(row.hash());
    }

    @Test
    @DisplayName("changes read back from jsonb, reordered and renumbered by Postgres, hash as they were stored")
    void jsonbRoundTripKeepsHash() {
        // ë, 名前: non-ASCII text; 1.50 and a 22-digit fraction; nested keys in reverse order.
        JsonNode changes = changes("""
                {"zeta": {"before": 1.50, "after": "Zoë 名前"},
                 "alpha": {"nested": {"y": 2, "x": {"b": 1.000000000000000000001, "a": null}}}}""");

        store.append(STREAM, event(OCCURRED, changes));

        StoredRow row = rows(STREAM).getFirst();
        assertThat(ChainHash.next(row.prevHash(), row.row())).isEqualTo(row.hash());
        assertThat(row.row().changes().get("zeta").get("after").stringValue()).isEqualTo("Zoë 名前");
    }

    private static JsonNode changes(String json) {
        return DECIMALS.readTree(json);
    }

    private static IncomingAuditEvent event(Instant occurredAt, JsonNode changes) {
        return new IncomingAuditEvent(UUID.randomUUID(), "appointment", "1.4.0", "Booking", UUID.randomUUID(),
                UUID.randomUUID(), "UPDATED", "user-7", "USER", List.of("patient", "staff"), occurredAt,
                "4bf92f3577b34da6a3ce929d0e0e4736", null, changes, null);
    }

    private record StoredRow(ChainRow row, String prevHash, String hash) {
    }

    private record Head(long lastSeq, String lastHash) {
    }

    private static List<StoredRow> rows(String stream) {
        return db.sql("""
                SELECT stream, seq, audit_id, service, service_version, entity_type, entity_id, subject_id, action,
                    actor, actor_type, actor_roles, occurred_at, received_at, trace_id, client_request_id,
                    changes::text AS changes, purpose, prev_hash, hash
                FROM audit.audit_event WHERE stream = :stream ORDER BY seq""")
                .param("stream", stream)
                .query((rs, rowNum) -> new StoredRow(row(rs), rs.getString("prev_hash"), rs.getString("hash")))
                .list();
    }

    private static ChainRow row(ResultSet rs) throws SQLException {
        return new ChainRow(rs.getString("stream"), rs.getLong("seq"), rs.getObject("audit_id", UUID.class),
                rs.getString("service"), rs.getString("service_version"), rs.getString("entity_type"),
                rs.getObject("entity_id", UUID.class), rs.getObject("subject_id", UUID.class), rs.getString("action"),
                rs.getString("actor"), rs.getString("actor_type"),
                List.of((String[]) rs.getArray("actor_roles").getArray()),
                rs.getObject("occurred_at", OffsetDateTime.class).toInstant(),
                rs.getObject("received_at", OffsetDateTime.class).toInstant(), rs.getString("trace_id"),
                rs.getString("client_request_id"), DECIMALS.readTree(rs.getString("changes")), rs.getString("purpose"));
    }

    private static Head head(String stream) {
        return db.sql("SELECT last_seq, last_hash FROM audit.stream_head WHERE stream = :stream")
                .param("stream", stream)
                .query((rs, rowNum) -> new Head(rs.getLong("last_seq"), rs.getString("last_hash")))
                .single();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class StoreContext {

        @Bean
        GatedDataSource dataSource() {
            return new GatedDataSource(new DriverManagerDataSource(AuditDatabase.POSTGRES.getJdbcUrl(),
                    AuditDatabase.RUNTIME, AuditDatabase.RUNTIME_PASSWORD));
        }

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        JdbcClient jdbcClient(DataSource dataSource) {
            return JdbcClient.create(dataSource);
        }

        @Bean
        AuditEventStore auditEventStore(JdbcClient jdbcClient) {
            return new AuditEventStore(jdbcClient, JsonMapper.builder().build(), Clock.fixed(NOW, ZoneOffset.UTC));
        }
    }

    /**
     * A DataSource that, while a barrier is set, holds every {@code UPDATE audit.stream_head} at the
     * barrier: two appends then both read the head and insert their rows before either moves it.
     */
    static final class GatedDataSource extends DelegatingDataSource {

        private volatile CyclicBarrier barrier;

        GatedDataSource(DataSource target) {
            super(target);
        }

        void holdHeadUpdates(CyclicBarrier barrier) {
            this.barrier = barrier;
        }

        @Override
        public Connection getConnection() throws SQLException {
            Connection connection = super.getConnection();
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Connection.class},
                    (proxy, method, args) -> {
                        Object result = call(connection, method, args);
                        CyclicBarrier held = barrier;
                        if (held != null && method.getName().equals("prepareStatement")
                                && ((String) args[0]).contains("UPDATE audit.stream_head")) {
                            return gated((PreparedStatement) result, held);
                        }
                        return result;
                    });
        }

        private PreparedStatement gated(PreparedStatement statement, CyclicBarrier held) {
            return (PreparedStatement) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] {PreparedStatement.class}, (proxy, method, args) -> {
                        if (method.getName().startsWith("execute")) {
                            held.await(10, TimeUnit.SECONDS);
                        }
                        return call(statement, method, args);
                    });
        }

        private static Object call(Object target, Method method, Object[] args) throws Throwable {
            try {
                return method.invoke(target, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }
    }
}

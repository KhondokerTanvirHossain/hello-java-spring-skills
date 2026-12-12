package com.elioo.audit.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.ListTopicsOptions;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.kafka.KafkaContainer;

import com.elioo.audit.AuditApplication;
import com.elioo.audit.AuditDatabase;
import com.elioo.audit.chain.ChainHash;
import com.elioo.audit.chain.ChainRow;

import io.micrometer.core.instrument.MeterRegistry;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The service as it runs (GUIDE §17): the real entry point on the runtime user, consuming
 * {@code appointment.audit.v1} from a broker. Records go in through a producer and come out as rows.
 */
@DisplayName("Audit ingest")
class AuditIngestIntegrationTest {

    private static final String TOPIC = "appointment.audit.v1";
    /** One Kafka image across tests and compose (A11). */
    private static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.2.2");
    private static final Duration WAIT = Duration.ofSeconds(60);
    /** Reads changes back from jsonb with fractions as BigDecimal, as the hash was taken. */
    private static final JsonMapper DECIMALS = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    private static ConfigurableApplicationContext context;
    private static KafkaProducer<byte[], byte[]> producer;
    private static Admin admin;
    private static MeterRegistry meters;

    @BeforeAll
    static void start() throws Exception {
        KAFKA.start();
        admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()));
        admin.createTopics(List.of(new NewTopic(TOPIC, 3, (short) 1))).all().get(30, TimeUnit.SECONDS);
        producer = new KafkaProducer<>(Map.of(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ProducerConfig.ACKS_CONFIG, "all"), new ByteArraySerializer(), new ByteArraySerializer());
        context = AuditApplication.start(
                "--AUDIT_DB_URL=" + AuditDatabase.POSTGRES.getJdbcUrl(),
                "--AUDIT_DB_USER=" + AuditDatabase.RUNTIME,
                "--AUDIT_DB_PASSWORD=" + AuditDatabase.RUNTIME_PASSWORD,
                "--server.port=0",
                "--server.address=127.0.0.1",
                AuditDatabase.digestArgs()[0],
                AuditDatabase.digestArgs()[1],
                "--MESSAGING_ENABLED=true",
                "--AUDIT_TOPICS=" + TOPIC,
                "--KAFKA_BOOTSTRAP_SERVERS=" + KAFKA.getBootstrapServers());
        meters = context.getBean(MeterRegistry.class);
    }

    @AfterAll
    static void stop() {
        if (context != null) {
            context.close();
        }
        if (producer != null) {
            producer.close();
        }
        if (admin != null) {
            admin.close();
        }
        KAFKA.stop();
    }

    @BeforeEach
    void clearAsOwner() throws SQLException {
        // The runtime user cannot delete an audit row; the owner clears up.
        try (Connection owner = AuditDatabase.asOwner(); Statement statement = owner.createStatement()) {
            statement.executeUpdate(
                    "TRUNCATE audit.audit_event, audit.audit_dedupe, audit.stream_head, audit.audit_quarantine");
        }
    }

    @Test
    @DisplayName("20 events on one key are stored in partition order, seq 1 to 20 on <topic>:<partition>, chain intact")
    void storesInPartitionOrder() throws Exception {
        byte[] key = utf8("Booking:" + UUID.randomUUID());
        List<UUID> sent = new ArrayList<>();
        int partition = -1;
        for (int i = 0; i < 20; i++) {
            UUID auditId = UUID.randomUUID();
            sent.add(auditId);
            partition = send(new ProducerRecord<>(TOPIC, key, event(auditId))).partition();
        }

        await().atMost(WAIT).until(() -> count("SELECT count(*) FROM audit.audit_event") == 20);

        List<StoredRow> rows = rows(TOPIC + ":" + partition);
        assertThat(rows).extracting(r -> r.row().seq())
                .containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L, 11L, 12L, 13L, 14L, 15L, 16L, 17L, 18L, 19L, 20L);
        assertThat(rows).extracting(r -> r.row().auditId()).containsExactlyElementsOf(sent);
        String previous = ChainHash.GENESIS;
        for (StoredRow row : rows) {
            assertThat(row.prevHash()).isEqualTo(previous);
            assertThat(ChainHash.next(previous, row.row())).as("hash of seq %d", row.row().seq()).isEqualTo(row.hash());
            previous = row.hash();
        }
        assertThat(head(TOPIC + ":" + partition)).isEqualTo(previous);
    }

    @Test
    @DisplayName("the same record delivered twice is stored once and counted as a duplicate")
    void duplicateDeliveryStoredOnce() throws Exception {
        UUID auditId = UUID.randomUUID();
        byte[] value = event(auditId);
        double stored = meters.get("audit.ingest.stored").counter().count();
        double duplicates = meters.get("audit.ingest.duplicates").counter().count();

        send(new ProducerRecord<>(TOPIC, utf8("Booking:1"), value));
        send(new ProducerRecord<>(TOPIC, utf8("Booking:1"), value));

        await().atMost(WAIT).until(() -> meters.get("audit.ingest.duplicates").counter().count() == duplicates + 1);
        assertThat(count("SELECT count(*) FROM audit.audit_event WHERE audit_id = '" + auditId + "'")).isEqualTo(1);
        assertThat(meters.get("audit.ingest.stored").counter().count()).isEqualTo(stored + 1);
    }

    @Test
    @DisplayName("a poison audit record goes to audit_quarantine, raw and without the message, the next record is stored, and nothing is dead-lettered")
    void poisonAuditRecordIsQuarantinedNotDeadLettered() throws Exception {
        // Not JSON and not UTF-8, in the key and the value: both must come back byte for byte.
        byte[] key = {'B', 'o', 'o', 'k', 'i', 'n', 'g', ':', (byte) 0xFF, (byte) 0xC3};
        byte[] poison = {'{', '"', 'a', 'u', 'd', 'i', 't', 'I', 'd', '"', ':', '"', (byte) 0xC3, (byte) 0x28, 0, '"'};
        // The refusal's wording: it must appear nowhere in the quarantine row.
        String refusal = "well-formed";
        assertThatThrownBy(() -> new AuditRecordReader().read(poison))
                .isInstanceOf(InvalidAuditRecordException.class).hasMessageContaining(refusal);
        ProducerRecord<byte[], byte[]> record = new ProducerRecord<>(TOPIC, null, key, poison, List.of(
                new RecordHeader("ce_id", utf8("not-an-event")),
                // NUL in a header: jsonb refuses it, and the quarantine insert must not fail forever on it.
                new RecordHeader("x-note", new byte[] {'a', 0, 'b'})));
        RecordMetadata quarantined = send(record);
        UUID next = UUID.randomUUID();
        send(new ProducerRecord<>(TOPIC, key, event(next)));

        await().atMost(WAIT).until(() ->
                count("SELECT count(*) FROM audit.audit_event WHERE audit_id = '" + next + "'") == 1);

        try (Connection owner = AuditDatabase.asOwner();
             PreparedStatement statement = owner.prepareStatement("""
                     SELECT topic, partition, record_offset, record_key, record_value, error_class,
                            headers->>'ce_id', row_to_json(q)::text FROM audit.audit_quarantine q""");
             ResultSet rs = statement.executeQuery()) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo(TOPIC);
            assertThat(rs.getInt(2)).isEqualTo(quarantined.partition());
            assertThat(rs.getLong(3)).isEqualTo(quarantined.offset());
            assertThat(rs.getBytes(4)).isEqualTo(key);
            assertThat(rs.getBytes(5)).isEqualTo(poison);
            assertThat(rs.getString(6)).isEqualTo(InvalidAuditRecordException.class.getName());
            assertThat(rs.getString(7)).isEqualTo("not-an-event");
            assertThat(rs.getString(8)).doesNotContain(refusal);
            assertThat(rs.next()).as("one quarantine row").isFalse();
        }
        assertThat(meters.get("audit.quarantine.records").gauge().value()).isEqualTo(1.0);
        assertThat(admin.listTopics(new ListTopicsOptions().listInternal(true)).names().get(30, TimeUnit.SECONDS))
                .noneMatch(name -> name.toLowerCase(Locale.ROOT).contains("dlt"));
    }

    @Test
    @DisplayName("with the database down the partition pauses and retries; once it is back, every event is stored, none quarantined")
    void databaseDownPausesAndRecovers() throws Exception {
        double transientRetries = transientRetries();
        double poisonRetries = retries("poison");
        List<UUID> sent = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        databaseDown();
        try {
            for (UUID auditId : sent) {
                send(new ProducerRecord<>(TOPIC, utf8("Booking:" + auditId), event(auditId)));
            }
            await().atMost(WAIT).until(() -> transientRetries() > transientRetries);
        } finally {
            databaseUp();
        }

        await().atMost(Duration.ofSeconds(120)).until(() -> count("SELECT count(*) FROM audit.audit_event") == 3);
        assertThat(count("SELECT count(*) FROM audit.audit_quarantine")).isZero();
        assertThat(rowsOf(sent)).isEqualTo(3);
        assertThat(retries("poison")).as("an outage is never a poison attempt").isEqualTo(poisonRetries);
    }

    /**
     * The database stops, as the service sees it: every connection it holds is cut and a new one is
     * refused, as when Postgres shuts down. The container itself keeps running: a restarted container
     * comes back on another host port, and a paused one leaves the connections half-open rather than down.
     */
    private static void databaseDown() throws SQLException {
        try (Connection superuser = AuditDatabase.asSuperuser(); Statement statement = superuser.createStatement()) {
            statement.execute("ALTER ROLE " + AuditDatabase.RUNTIME + " NOLOGIN");
            statement.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = '"
                    + AuditDatabase.RUNTIME + "'");
        }
    }

    private static void databaseUp() throws SQLException {
        try (Connection superuser = AuditDatabase.asSuperuser(); Statement statement = superuser.createStatement()) {
            statement.execute("ALTER ROLE " + AuditDatabase.RUNTIME + " LOGIN");
        }
    }

    private static double transientRetries() {
        return retries("transient");
    }

    private static double retries(String kind) {
        return meters.get("elioo.messaging.retries").tag("kind", kind).counter().count();
    }

    private static RecordMetadata send(ProducerRecord<byte[], byte[]> record) throws Exception {
        return producer.send(record).get(30, TimeUnit.SECONDS);
    }

    /** One event as the kit writes it, with a fraction in its changes (read as BigDecimal end to end). */
    private static byte[] event(UUID auditId) {
        return utf8("""
                {"auditId": "%s", "service": "appointment", "serviceVersion": "1.4.0", "entityType": "Booking",
                 "entityId": "%s", "subjectId": null, "action": "UPDATED", "actor": "user-7", "actorType": "USER",
                 "actorRoles": ["patient"], "occurredAt": "%s", "traceId": "4bf92f3577b34da6a3ce929d0e0e4736",
                 "clientRequestId": null, "purpose": null,
                 "changes": {"fee": {"before": 5.50, "after": 1.000000000000000000001}}}"""
                .formatted(auditId, UUID.randomUUID(), Instant.now()));
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static long count(String sql) throws SQLException {
        try (Connection owner = AuditDatabase.asOwner();
             PreparedStatement statement = owner.prepareStatement(sql);
             ResultSet rs = statement.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static long rowsOf(List<UUID> auditIds) throws SQLException {
        try (Connection owner = AuditDatabase.asOwner();
             PreparedStatement statement = owner.prepareStatement(
                     "SELECT count(*) FROM audit.audit_event WHERE audit_id = ANY (?)")) {
            statement.setArray(1, owner.createArrayOf("uuid", auditIds.toArray()));
            try (ResultSet rs = statement.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private record StoredRow(ChainRow row, String prevHash, String hash) {
    }

    private static List<StoredRow> rows(String stream) throws SQLException {
        List<StoredRow> rows = new ArrayList<>();
        try (Connection owner = AuditDatabase.asOwner();
             PreparedStatement statement = owner.prepareStatement("""
                     SELECT stream, seq, audit_id, service, service_version, entity_type, entity_id, subject_id, action,
                         actor, actor_type, actor_roles, occurred_at, received_at, trace_id, client_request_id,
                         changes::text AS changes, purpose, prev_hash, hash
                     FROM audit.audit_event WHERE stream = ? ORDER BY seq""")) {
            statement.setString(1, stream);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    rows.add(new StoredRow(row(rs), rs.getString("prev_hash"), rs.getString("hash")));
                }
            }
        }
        return rows;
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

    private static String head(String stream) throws SQLException {
        try (Connection owner = AuditDatabase.asOwner();
             PreparedStatement statement = owner.prepareStatement(
                     "SELECT last_hash FROM audit.stream_head WHERE stream = ?")) {
            statement.setString(1, stream);
            try (ResultSet rs = statement.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }
}

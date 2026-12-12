package com.elioo.audit.ingest;

import static org.assertj.core.api.Assertions.assertThat;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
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

import io.micrometer.core.instrument.MeterRegistry;

/**
 * The activity ingest as the service runs it (GUIDE §17): the real entry point on the runtime user,
 * consuming {@code gateway.activity.v1} from a broker. Records go in through a producer and come out as
 * rows of {@code activity_record}.
 */
@DisplayName("Activity ingest")
class ActivityIngestIntegrationTest {

    private static final String TOPIC = "gateway.activity.v1";
    /** One Kafka image across tests and compose (A11). */
    private static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.2.2");
    private static final Duration WAIT = Duration.ofSeconds(60);

    private static ConfigurableApplicationContext context;
    private static KafkaProducer<byte[], byte[]> producer;
    private static Admin admin;
    private static MeterRegistry meters;

    @BeforeAll
    static void start() throws Exception {
        KAFKA.start();
        admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()));
        admin.createTopics(List.of(new NewTopic(TOPIC, 6, (short) 1))).all().get(30, TimeUnit.SECONDS);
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
        // The runtime user cannot delete a row; the owner clears up.
        try (Connection owner = AuditDatabase.asOwner(); Statement statement = owner.createStatement()) {
            statement.executeUpdate("TRUNCATE audit.activity_record, audit.audit_quarantine");
        }
    }

    @Test
    @DisplayName("100 records are stored as 100 rows, every field, with received_at set by the service")
    void storesBatch() throws Exception {
        double stored = counter("activity.stored");
        Instant before = Instant.now();
        List<Future<?>> sends = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            sends.add(producer.send(new ProducerRecord<>(TOPIC, utf8("user-" + i), record("/api/v2/bookings/{id}"))));
        }
        for (Future<?> send : sends) {
            send.get(30, TimeUnit.SECONDS);
        }

        await().atMost(WAIT).until(() -> count("SELECT count(*) FROM audit.activity_record") == 100);

        assertThat(counter("activity.stored")).isEqualTo(stored + 100);
        assertThat(count("SELECT count(DISTINCT id) FROM audit.activity_record")).isEqualTo(100);
        try (Connection owner = AuditDatabase.asOwner();
             PreparedStatement statement = owner.prepareStatement("""
                     SELECT user_id, method, route, status, duration_ms, trace_id, host(client_ip), app_version,
                            platform, gateway_instance, occurred_at, received_at FROM audit.activity_record LIMIT 1""");
             ResultSet rs = statement.executeQuery()) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo("8d2c4e6f-1a3b-7c5d-9e7f-0a1b2c3d4e5f");
            assertThat(rs.getString(2)).isEqualTo("GET");
            assertThat(rs.getString(3)).isEqualTo("/api/v2/bookings/{id}");
            assertThat(rs.getInt(4)).isEqualTo(200);
            assertThat(rs.getInt(5)).isEqualTo(42);
            assertThat(rs.getString(6)).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
            assertThat(rs.getString(7)).isEqualTo("203.0.113.7");
            assertThat(rs.getString(8)).isEqualTo("elioo-patient/3.8.1");
            assertThat(rs.getString(9)).isEqualTo("iOS 18.2");
            assertThat(rs.getString(10)).isEqualTo("gateway-1");
            assertThat(rs.getObject(11, OffsetDateTime.class).toInstant()).isEqualTo(TIME);
            assertThat(rs.getObject(12, OffsetDateTime.class).toInstant()).isAfterOrEqualTo(before.minusSeconds(1));
        }
    }

    @Test
    @DisplayName("1 bad record in 10 is dropped and counted: 9 rows, nothing in quarantine")
    void poisonDroppedAndCounted() throws Exception {
        double dropped = counter("activity.poison.dropped");
        double stored = counter("activity.stored");
        for (int i = 0; i < 10; i++) {
            byte[] value = i == 4 ? utf8("{\"method\":\"GET\",\"route\":\"/x\"}") : record("/x");
            producer.send(new ProducerRecord<>(TOPIC, utf8("k"), value)).get(30, TimeUnit.SECONDS);
        }

        await().atMost(WAIT).until(() -> counter("activity.stored") == stored + 9);

        assertThat(count("SELECT count(*) FROM audit.activity_record")).isEqualTo(9);
        assertThat(counter("activity.poison.dropped")).isEqualTo(dropped + 1);
        assertThat(count("SELECT count(*) FROM audit.audit_quarantine")).isZero();
    }

    @Test
    @DisplayName("a value no column could hold is dropped as poison, and a bad client address is stored as null")
    void unstorableValuesNeverStickInTheBatch() throws Exception {
        double dropped = counter("activity.poison.dropped");
        double stored = counter("activity.stored");
        send(recordWith("route", "/" + "x".repeat(5000)));
        send(recordWith("userId", "a\u0000b"));
        send(recordWith("clientIp", "not-an-ip"));
        send(record("/after"));

        await().atMost(WAIT).until(() -> counter("activity.stored") == stored + 2);

        assertThat(counter("activity.poison.dropped")).isEqualTo(dropped + 2);
        assertThat(count("SELECT count(*) FROM audit.activity_record WHERE client_ip IS NULL")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM audit.activity_record")).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM audit.audit_quarantine")).isZero();
    }

    @Test
    @DisplayName("a route with a UUID and a query string, from an older gateway, is stored masked and counted")
    void sanitisesRouteFromOlderEmitter() throws Exception {
        double sanitised = counter("activity.sanitised");
        send(record("/api/v2/appointment/patient/bookings/3f9c2d1e-84b7-7c55-a0e3-6b1d9f4a7c28?q=1"));

        await().atMost(WAIT).until(() -> count("SELECT count(*) FROM audit.activity_record") == 1);

        assertThat(string("SELECT route FROM audit.activity_record"))
                .isEqualTo("/api/v2/appointment/patient/bookings/{id}");
        assertThat(counter("activity.sanitised")).isEqualTo(sanitised + 1);
    }

    @Test
    @DisplayName("the same record delivered twice is stored twice: no dedupe, and the table keeps no hash chain")
    void duplicatesTolerated() throws Exception {
        byte[] value = record("/x");
        send(value);
        send(value);

        await().atMost(WAIT).until(() -> count("SELECT count(*) FROM audit.activity_record") == 2);

        assertThat(count("SELECT count(DISTINCT id) FROM audit.activity_record")).isEqualTo(2);
    }

    @Test
    @DisplayName("with the database down the batch is retried in place; once it is back, every record is stored once or more, none quarantined")
    void databaseDownRetriesTheBatch() throws Exception {
        double retries = transientRetries();
        databaseDown();
        try {
            for (int i = 0; i < 5; i++) {
                send(record("/down"));
            }
            await().atMost(WAIT).until(() -> transientRetries() > retries);
        } finally {
            databaseUp();
        }

        await().atMost(Duration.ofSeconds(120)).until(() -> count("SELECT count(*) FROM audit.activity_record") >= 5);
        assertThat(count("SELECT count(*) FROM audit.audit_quarantine")).isZero();
    }

    private static final Instant TIME = Instant.parse("2026-12-06T09:15:30.123Z");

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
        return meters.get("elioo.messaging.retries").tag("kind", "transient").counter().count();
    }

    private static double counter(String name) {
        var found = meters.find(name).counter();
        return found == null ? 0 : found.count();
    }

    private static void send(byte[] value) throws Exception {
        producer.send(new ProducerRecord<>(TOPIC, utf8("k"), value)).get(30, TimeUnit.SECONDS);
    }

    private static byte[] record(String route) {
        return recordWith("route", route);
    }

    /** The gateway's record (spec §5.6), one field replaced. */
    private static byte[] recordWith(String field, String value) {
        Map<String, String> fields = new LinkedHashMap<>(Map.of(
                "userId", "8d2c4e6f-1a3b-7c5d-9e7f-0a1b2c3d4e5f", "method", "GET", "route", "/x",
                "traceId", "4bf92f3577b34da6a3ce929d0e0e4736", "clientIp", "203.0.113.7",
                "appVersion", "elioo-patient/3.8.1", "platform", "iOS 18.2", "gatewayInstance", "gateway-1"));
        fields.put(field, value);
        StringBuilder json = new StringBuilder("{\"time\":\"" + TIME + "\",\"status\":200,\"durationMs\":42");
        fields.forEach((name, text) -> json.append(",\"").append(name).append("\":\"")
                .append(text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\u0000", "\\u0000")).append('"'));
        return utf8(json.append('}').toString());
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

    private static String string(String sql) throws SQLException {
        try (Connection owner = AuditDatabase.asOwner();
             PreparedStatement statement = owner.prepareStatement(sql);
             ResultSet rs = statement.executeQuery()) {
            rs.next();
            return rs.getString(1);
        }
    }
}

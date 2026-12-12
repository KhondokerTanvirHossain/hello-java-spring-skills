package com.elioo.audit.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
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
import com.elioo.audit.chain.ChainVerifier;
import com.elioo.audit.chain.VerificationReport;

/**
 * One chain per tenant and topic partition (T§5.7, R7), as the service runs: records with and without the
 * {@code tenant-id} header on two services' topics, from a broker, come out as rows of their own streams.
 * Tenancy is off here: a record's header is honoured whatever the switch says.
 */
@DisplayName("Tenant audit streams")
class TenantStreamsIntegrationTest {

    private static final String APPOINTMENT = "appointment.audit.v1";
    private static final String BILLING = "billing.audit.v1";
    private static final String ACTIVITY = "gateway.activity.v1";
    private static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.2.2");
    private static final Duration WAIT = Duration.ofSeconds(60);

    private static ConfigurableApplicationContext context;
    private static KafkaProducer<byte[], byte[]> producer;
    private static Admin admin;

    @BeforeAll
    static void start() throws Exception {
        KAFKA.start();
        admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()));
        admin.createTopics(List.of(new NewTopic(APPOINTMENT, 1, (short) 1), new NewTopic(BILLING, 1, (short) 1),
                new NewTopic(ACTIVITY, 1, (short) 1))).all().get(30, TimeUnit.SECONDS);
        producer = new KafkaProducer<>(Map.of(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ProducerConfig.ACKS_CONFIG, "all"), new ByteArraySerializer(), new ByteArraySerializer());
        Path digests = Files.createTempDirectory("audit-tenant-digests");
        context = AuditApplication.start(
                "--AUDIT_DB_URL=" + AuditDatabase.POSTGRES.getJdbcUrl(),
                "--AUDIT_DB_USER=" + AuditDatabase.RUNTIME,
                "--AUDIT_DB_PASSWORD=" + AuditDatabase.RUNTIME_PASSWORD,
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--AUDIT_DIGEST_DESTINATION=" + digests.toUri(),
                "--AUDIT_DIGEST_KEY=" + AuditDatabase.DIGEST_KEY,
                "--MESSAGING_ENABLED=true",
                "--AUDIT_TOPICS=" + APPOINTMENT + "," + BILLING,
                "--KAFKA_BOOTSTRAP_SERVERS=" + KAFKA.getBootstrapServers());
    }

    @AfterAll
    static void stop() throws SQLException {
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
        clearAsOwner();
    }

    @BeforeEach
    void clean() throws SQLException {
        clearAsOwner();
    }

    private static void clearAsOwner() throws SQLException {
        // The runtime user cannot delete a row; the owner clears up, so no other test class sees these streams.
        try (Connection owner = AuditDatabase.asOwner(); Statement statement = owner.createStatement()) {
            statement.executeUpdate("TRUNCATE audit.audit_event, audit.audit_dedupe, audit.stream_head,"
                    + " audit.chain_anchor, audit.audit_quarantine, audit.activity_record, audit.tenant_removal");
        }
    }

    @Test
    @DisplayName("each tenant gets its own chain: acme/ and beta/ streams of one topic partition start at seq 1 on 64 zeros")
    void eachTenantGetsItsOwnChain() throws Exception {
        send(APPOINTMENT, "acme", event("appointment"));
        send(APPOINTMENT, "beta", event("appointment"));
        send(APPOINTMENT, "acme", event("appointment"));
        send(BILLING, "acme", event("billing"));

        await().atMost(WAIT).until(() -> count("SELECT count(*) FROM audit.audit_event") == 4);

        assertThat(streams()).containsExactly("acme/appointment.audit.v1:0", "acme/billing.audit.v1:0",
                "beta/appointment.audit.v1:0");
        assertThat(seqs("acme/appointment.audit.v1:0")).containsExactly(1L, 2L);
        assertThat(seqs("beta/appointment.audit.v1:0")).containsExactly(1L);
        assertThat(seqs("acme/billing.audit.v1:0")).containsExactly(1L);
        assertThat(firstPrevHash("acme/appointment.audit.v1:0")).isEqualTo(ChainHash.GENESIS);
        assertThat(firstPrevHash("beta/appointment.audit.v1:0")).isEqualTo(ChainHash.GENESIS);
        assertThat(text("SELECT string_agg(DISTINCT tenant_id, ',' ORDER BY tenant_id) FROM audit.audit_event"))
                .isEqualTo("acme,beta");
    }

    @Test
    @DisplayName("a record with no header is stored as today: stream <topic>:<partition>, tenant_id null")
    void untenantedRecordsAreStoredAsToday() throws Exception {
        send(APPOINTMENT, null, event("appointment"));

        await().atMost(WAIT).until(() -> count("SELECT count(*) FROM audit.audit_event") == 1);

        assertThat(streams()).containsExactly("appointment.audit.v1:0");
        assertThat(count("SELECT count(*) FROM audit.audit_event WHERE tenant_id IS NULL")).isEqualTo(1);
    }

    @Test
    @DisplayName("a header that is not a slug quarantines the record with its tenant unset; a good record behind it is stored")
    void invalidTenantHeaderIsQuarantinedWithItsTenantUnset() throws Exception {
        send(APPOINTMENT, "Not A Slug", event("appointment"));
        send(APPOINTMENT, "acme", event("appointment"));

        await().atMost(WAIT).until(() -> count("SELECT count(*) FROM audit.audit_event") == 1
                && count("SELECT count(*) FROM audit.audit_quarantine") == 1);

        assertThat(text("SELECT error_class FROM audit.audit_quarantine"))
                .isEqualTo("com.elioo.audit.ingest.InvalidAuditRecordException");
        assertThat(count("SELECT count(*) FROM audit.audit_quarantine WHERE tenant_id IS NOT NULL")).isZero();
        assertThat(text("SELECT headers->>'tenant-id' FROM audit.audit_quarantine")).isEqualTo("Not A Slug");
        assertThat(streams()).containsExactly("acme/appointment.audit.v1:0");
    }

    @Test
    @DisplayName("an activity record with a tenant-id header is stored with that tenant; one without has none")
    void activityRecordCarriesTheTenant() throws Exception {
        send(ACTIVITY, "acme", activity());
        send(ACTIVITY, null, activity());

        await().atMost(WAIT).until(() -> count("SELECT count(*) FROM audit.activity_record") == 2);

        assertThat(count("SELECT count(*) FROM audit.activity_record WHERE tenant_id = 'acme'")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM audit.activity_record WHERE tenant_id IS NULL")).isEqualTo(1);
    }

    @Test
    @DisplayName("verifyAll is intact with tenants, a tenantless stream and the console side by side; verifyTenant sees one tenant")
    void verifyAllIntactWithTenants() throws Exception {
        send(APPOINTMENT, "acme", event("appointment"));
        send(APPOINTMENT, "acme", event("appointment"));
        send(APPOINTMENT, "beta", event("appointment"));
        send(APPOINTMENT, null, event("appointment"));

        await().atMost(WAIT).until(() -> count("SELECT count(*) FROM audit.audit_event") == 4);
        ChainVerifier verifier = context.getBean(ChainVerifier.class);

        VerificationReport all = verifier.verifyAll();
        VerificationReport acme = verifier.verifyTenant("acme");

        assertThat(all.intact()).isTrue();
        assertThat(all.streams()).extracting(VerificationReport.StreamResult::stream)
                .containsExactly("acme/appointment.audit.v1:0", "appointment.audit.v1:0", "beta/appointment.audit.v1:0");
        assertThat(acme.intact()).isTrue();
        assertThat(acme.streams()).extracting(VerificationReport.StreamResult::stream)
                .containsExactly("acme/appointment.audit.v1:0");
        assertThat(acme.streams().getFirst().rowsChecked()).isEqualTo(2);
    }

    private static void send(String topic, String tenant, byte[] value) throws Exception {
        List<Header> headers = tenant == null ? List.of()
                : List.of(new RecordHeader("tenant-id", tenant.getBytes(StandardCharsets.UTF_8)));
        producer.send(new ProducerRecord<byte[], byte[]>(topic, (Integer) null, (byte[]) null, value, headers)).get(30, TimeUnit.SECONDS);
    }

    private static byte[] event(String service) {
        return utf8("""
                {"auditId": "%s", "service": "%s", "serviceVersion": "1.4.0", "entityType": "Booking",
                 "entityId": "%s", "subjectId": null, "action": "UPDATED", "actor": "user-7", "actorType": "USER",
                 "actorRoles": ["patient"], "occurredAt": "%s", "traceId": null, "clientRequestId": null,
                 "purpose": null, "changes": {"status": {"before": "NEW", "after": "PAID"}}}"""
                .formatted(UUID.randomUUID(), service, UUID.randomUUID(), Instant.now()));
    }

    private static byte[] activity() {
        return utf8("""
                {"time":"%s","status":200,"durationMs":42,"userId":"user-7","method":"GET","route":"/api/v2/bookings/{id}",
                 "traceId":"4bf92f3577b34da6a3ce929d0e0e4736","clientIp":"203.0.113.7","appVersion":"elioo-patient/3.8.1",
                 "platform":"iOS 18.2","gatewayInstance":"gateway-1"}""".formatted(Instant.now()));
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

    private static String text(String sql) throws SQLException {
        try (Connection owner = AuditDatabase.asOwner();
             PreparedStatement statement = owner.prepareStatement(sql);
             ResultSet rs = statement.executeQuery()) {
            assertThat(rs.next()).isTrue();
            return rs.getString(1);
        }
    }

    private static List<String> streams() throws SQLException {
        return list("SELECT DISTINCT stream FROM audit.audit_event ORDER BY stream", String.class);
    }

    private static List<Long> seqs(String stream) throws SQLException {
        return list("SELECT seq FROM audit.audit_event WHERE stream = '" + stream + "' ORDER BY seq", Long.class);
    }

    private static String firstPrevHash(String stream) throws SQLException {
        return text("SELECT prev_hash FROM audit.audit_event WHERE stream = '" + stream + "' AND seq = 1");
    }

    private static <T> List<T> list(String sql, Class<T> type) throws SQLException {
        List<T> values = new java.util.ArrayList<>();
        try (Connection owner = AuditDatabase.asOwner();
             PreparedStatement statement = owner.prepareStatement(sql);
             ResultSet rs = statement.executeQuery()) {
            while (rs.next()) {
                values.add(rs.getObject(1, type));
            }
        }
        return values;
    }
}

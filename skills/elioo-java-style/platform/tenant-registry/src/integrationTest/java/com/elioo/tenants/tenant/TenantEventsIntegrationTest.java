package com.elioo.tenants.tenant;

import static com.elioo.tenants.tenant.TenantFixtures.slug;
import static com.elioo.tenants.tenant.TenantFixtures.tenant;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.tenants.TenantRegistryApplication;
import com.elioo.tenants.core.messaging.OutboxStore;
import com.elioo.tenants.support.DownPort;
import com.elioo.tenants.support.KafkaSupport;
import com.elioo.tenants.support.RegistryDatabase;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

import tools.jackson.databind.json.JsonMapper;

/**
 * The registry's whole application against its Postgres and a Kafka broker, with the service's own DataSource and relay
 * lock running as the runtime user (registry_app): what the outbox needs of the grants (insert, mark published, delete,
 * the sequence) is exercised by the wired writer and relay, not by a test user.
 *
 * <p>The context is closed after the class: with messaging on, its listeners would go on reading the reports and results
 * the other classes send, and write them into the same registry database.
 */
@SpringBootTest(classes = TenantRegistryApplication.class)
@TestPropertySource(locations = "classpath:registry-service.properties")
@DirtiesContext
@DisplayName("TenantEvents")
class TenantEventsIntegrationTest {

    private static final String TOPIC = "platform.tenant.v1";

    static {
        KafkaSupport.ensureTopic(TOPIC, true);
    }

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("REGISTRY_DB_URL", RegistryDatabase.POSTGRES::getJdbcUrl);
        registry.add("REGISTRY_DB_USER", () -> RegistryDatabase.RUNTIME);
        registry.add("REGISTRY_DB_PASSWORD", () -> RegistryDatabase.RUNTIME_PASSWORD);
        registry.add("REGISTRY_JWT_ISSUER_URI", () -> DownPort.url() + "/realms/platform");
        registry.add("MESSAGING_ENABLED", () -> "true");
        registry.add("KAFKA_BOOTSTRAP_SERVERS", KafkaSupport.KAFKA::getBootstrapServers);
    }

    private static Schema schema;

    @Autowired
    private TenantStore store;
    @Autowired
    private TenantEvents events;
    @Autowired
    private TransactionTemplate tx;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private OutboxStore outbox;

    @BeforeAll
    static void loadSchema() throws Exception {
        try (InputStream in = TenantEventsIntegrationTest.class.getResourceAsStream("/tenancy/platform.tenant.v1.schema.json")) {
            schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static String header(ConsumerRecord<String, String> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    private static ConsumerRecord<String, String> awaitRecord(String key) {
        ConsumerRecord<String, String>[] found = new ConsumerRecord[1];
        await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(500)).untilAsserted(() -> {
            found[0] = KafkaSupport.consumeAll(TOPIC, Duration.ofSeconds(2)).stream()
                    .filter(r -> key.equals(r.key())).findFirst().orElse(null);
            assertThat(found[0]).as("a record keyed " + key).isNotNull();
        });
        return found[0];
    }

    @Test
    @DisplayName("a published tenant reaches the topic keyed by its slug, with the tenant-id and CloudEvents headers")
    void publishedRecordReachesTheTopicKeyedBySlug() {
        String slug = slug();
        Tenant tenant = tenant(slug, "portal-" + slug + ".example.org");

        tx.executeWithoutResult(status -> {
            store.insert(tenant);
            events.published(tenant);
        });

        ConsumerRecord<String, String> record = awaitRecord(slug);
        assertThat(record.key()).isEqualTo(slug);
        assertThat(header(record, "tenant-id")).isEqualTo(slug);
        assertThat(header(record, "ce_source")).isEqualTo("/tenant-registry");
        assertThat(header(record, "ce_type")).isEqualTo("platform.tenant.provisioning");
        assertThat(header(record, "ce_specversion")).isEqualTo("1.0");
        assertThat(header(record, "ce_id")).isNotBlank();
        assertThat(header(record, "content-type")).isEqualTo("application/json");
        // The outbox column is jsonb, so the keys come back in jsonb's order; the value is the contract's JSON all the same.
        assertThat(JsonMapper.builder().build().readTree(record.value()).get("id").asString()).isEqualTo(slug);
        assertThat(JsonMapper.builder().build().readTree(record.value()).get("name").asString()).isEqualTo(tenant.name());
        assertThat(tenant.name()).isEqualTo("Tenant " + slug);
        assertThat(schema.validate(record.value(), InputFormat.JSON)).isEmpty();

        // The relay marked the row published, as the runtime user.
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(jdbc.sql(
                "SELECT count(*) FROM registry.outbox_event WHERE event_key = :key AND published_at IS NOT NULL")
                .param("key", slug).query(Integer.class).single()).isEqualTo(1));
        // And the housekeeping delete (the relay's own statement) is allowed to the runtime user.
        assertThat(outbox.deletePublishedBefore(Instant.now().plus(Duration.ofHours(1)), 1000)).isGreaterThanOrEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM registry.outbox_event WHERE event_key = :key").param("key", slug)
                .query(Integer.class).single()).isZero();
    }

    @Test
    @DisplayName("a change that rolls back publishes nothing, and an event cannot be written outside a transaction")
    void rollbackPublishesNothing() {
        String rolledBack = slug();
        Tenant lost = tenant(rolledBack);
        tx.executeWithoutResult(status -> {
            store.insert(lost);
            events.published(lost);
            status.setRollbackOnly();
        });
        assertThat(store.find(rolledBack)).isEmpty();
        assertThat(jdbc.sql("SELECT count(*) FROM registry.outbox_event WHERE event_key = :key").param("key", rolledBack)
                .query(Integer.class).single()).isZero();

        // A committed event after it proves the relay was running; the rolled-back one never arrives.
        String kept = slug();
        Tenant control = tenant(kept);
        tx.executeWithoutResult(status -> {
            store.insert(control);
            events.published(control);
        });
        awaitRecord(kept);
        assertThat(KafkaSupport.consumeAll(TOPIC, Duration.ofSeconds(3))).extracting(ConsumerRecord::key)
                .doesNotContain(rolledBack);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> events.published(control))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("the runtime user can insert, mark published and delete outbox rows, and use its sequence")
    void runtimeUserCanUseTheOutbox() throws SQLException {
        UUID id = UUID.randomUUID();
        try (Connection connection = RegistryDatabase.asRuntime()) {
            long seq;
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO registry.outbox_event (id, topic, event_key, headers, payload)"
                            + " VALUES (?, 'platform.tenant.v1', 'grant-probe', '{}'::jsonb, '{}'::jsonb) RETURNING seq")) {
                insert.setObject(1, id);
                try (ResultSet rs = insert.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    seq = rs.getLong(1);
                }
            }
            try (PreparedStatement mark = connection.prepareStatement(
                    "UPDATE registry.outbox_event SET published_at = now() WHERE seq = ?")) {
                mark.setLong(1, seq);
                assertThat(mark.executeUpdate()).isEqualTo(1);
            }
            try (PreparedStatement delete = connection.prepareStatement("DELETE FROM registry.outbox_event WHERE seq = ?")) {
                delete.setLong(1, seq);
                assertThat(delete.executeUpdate()).isEqualTo(1);
            }
        }
    }

}

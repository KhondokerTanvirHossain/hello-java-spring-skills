package com.elioo.reporting.integration.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;

import com.elioo.reporting.appointment.adapter.in.messaging.AppointmentChangeListener;
import com.elioo.reporting.core.messaging.CloudEventHeaders;
import com.elioo.reporting.core.messaging.TopicName;
import com.elioo.reporting.core.tenancy.MigrationResult;
import com.elioo.reporting.core.tenancy.TenantDirectory;
import com.elioo.reporting.core.tenancy.TenantNames;
import com.elioo.reporting.core.tenancy.TenantSchemaMigrator;
import com.elioo.reporting.core.util.Ids;
import com.elioo.reporting.integration.messaging.AbstractMessagingIntegrationTest;
import com.elioo.reporting.integration.tenancy.TenancySql;

/**
 * The reporting service's copy of {@code appointment.appointment.v1} on the tenant data path (P51, GUIDE §16, §18): a
 * record is applied in the tenant its {@code tenant-id} header names, so it lands in that tenant's schema and in no
 * other. The demo tenant {@code acme} is provisioned on {@code shared-1}, its schema migrated with the service's tenant
 * changelog and its {@code platform.tenant.v1} record handed to the running service's tenant directory, as the registry
 * and the migrator do; {@code beta} is the kit's test tenant. The record is sent as appointment's relay sends it under
 * tenancy: key {@code acme:<id>}, header {@code tenant-id: acme}.
 */
@DisplayName("Reporting applies each record in its header's tenant")
@Import(ReportingTenantIntegrationTest.TopicsFirst.class)
class ReportingTenantIntegrationTest extends AbstractMessagingIntegrationTest {

    private static final String TOPIC = AppointmentChangeListener.TOPIC;
    private static final String TENANT_HEADER = "tenant-id";
    private static final Duration WAIT = Duration.ofSeconds(60);
    private static final long SEND_SECONDS = 10;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    private TenantDirectory directory;

    /** The topic the listener reads and its dead-letter topic, made before the listener subscribes. */
    record Topics(String source, String deadLetter) { }

    @TestConfiguration(proxyBeanMethods = false)
    static class TopicsFirst {

        @Bean
        Topics appointmentTopics(@Value("${spring.application.name}") String service) {
            Topics topics = new Topics(TOPIC, TopicName.deadLetter(service, TOPIC));
            ensureTopic(topics.source(), true);
            ensureTopic(topics.deadLetter(), false);
            return topics;
        }
    }

    /** Provisions and migrates acme once: both steps are idempotent. */
    @BeforeAll
    static void provisionAcme() throws SQLException {
        String database = TenancySql.databaseOf(TenancySql.SHARED_ALIAS);
        TenancySql.provision(database, "acme");
        MigrationResult result = new TenantSchemaMigrator(TenancySql.tenancy(Map.of(TenancySql.SHARED_ALIAS, database)),
                TenancySql.migrate(2), TenancySql.SERVICE, Clock.systemUTC())
                .migrateTenant(TenancySql.tenant("acme", TenancySql.SHARED_ALIAS));
        assertThat(result.status()).as("acme migrated").isEqualTo(MigrationResult.Status.SUCCEEDED);
    }

    /** acme's record, as the registry publishes it; then its copy emptied. */
    @BeforeEach
    void acme() throws SQLException {
        directory.apply("acme", """
                {"id": "acme", "name": "Acme Clinic", "status": "active", "modes": ["organization"],
                 "identity": {"realm": null, "organizationId": null, "clientIds": []}, "hosts": [],
                 "placements": {"%s": {"database": "%s", "schema": "t_acme"}},
                 "plan": "standard", "limits": {"requestsPerSecond": 50},
                 "updatedAt": "2026-12-08T09:00:00Z"}
                """.formatted(TenancySql.CONTEXT, TenancySql.SHARED_ALIAS));
        try (Connection superuser = TenancySql.superuser(TenancySql.databaseOf(TenancySql.SHARED_ALIAS));
                Statement statement = superuser.createStatement()) {
            statement.execute("TRUNCATE t_acme.appointment_view");
        }
    }

    /** A {@code CREATED} event's value, as appointment's relay sends it. */
    private static String created(UUID id) {
        return """
                {"id": "%s", "version": 1, "change": "CREATED", "occurredAt": "2026-11-30T08:00:00Z",
                 "data": {"appointmentId": "%s", "doctorId": "%s", "patientId": "%s",
                          "startsAt": "2026-12-03T09:30:00Z", "status": "REQUESTED"}}
                """.formatted(id, id, Ids.newId(), Ids.newId());
    }

    private static long count(String schema, UUID id) throws SQLException {
        try (Connection superuser = TenancySql.superuser(TenancySql.databaseOf(TenancySql.SHARED_ALIAS));
                Statement statement = superuser.createStatement();
                ResultSet rows = statement.executeQuery("SELECT count(*) FROM " + schema
                        + ".appointment_view WHERE id = '" + id + "'")) {
            rows.next();
            return rows.getLong(1);
        }
    }

    @Test
    @DisplayName("a record with tenant-id acme lands in t_acme.appointment_view only")
    void eventLandsInHeaderTenantSchema() throws SQLException {
        UUID id = Ids.newId();
        ProducerRecord<String, String> record = new ProducerRecord<>(TOPIC, "acme:" + id, created(id));
        record.headers().add(TENANT_HEADER, "acme".getBytes(StandardCharsets.UTF_8));
        record.headers().add(CloudEventHeaders.ID, Ids.newId().toString().getBytes(StandardCharsets.UTF_8));
        kafkaTemplate.send(record).orTimeout(SEND_SECONDS, TimeUnit.SECONDS).join();

        await().atMost(WAIT).untilAsserted(() -> assertThat(count(TenantNames.schema("acme"), id)).isEqualTo(1));
        for (String other : List.of("beta", "alpha")) {
            assertThat(count(TenantNames.schema(other), id)).as(other + "'s copy").isZero();
        }
    }
}

package com.elioo.analytics.integration.appointmentsperdoctorday;

import static com.elioo.analytics.integration.appointmentsperdoctorday.AbstractAnalyticsIntegrationTest.DEC_10_9AM;
import static com.elioo.analytics.integration.appointmentsperdoctorday.AbstractAnalyticsIntegrationTest.DOCTOR_A;
import static com.elioo.analytics.integration.appointmentsperdoctorday.AbstractAnalyticsIntegrationTest.DOCTOR_B;
import static com.elioo.analytics.integration.appointmentsperdoctorday.AbstractAnalyticsIntegrationTest.EMPTIED_TABLES;
import static com.elioo.analytics.integration.appointmentsperdoctorday.AbstractAnalyticsIntegrationTest.REPORT;
import static com.elioo.analytics.integration.appointmentsperdoctorday.AbstractAnalyticsIntegrationTest.SOURCE_ROWS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;

import com.elioo.analytics.appointmentsperdoctorday.adapter.in.messaging.TenantRemovedListener;
import com.elioo.analytics.appointmentsperdoctorday.application.port.in.RefreshReportUseCase;
import com.elioo.analytics.core.messaging.CloudEventHeaders;
import com.elioo.analytics.core.messaging.TopicName;
import com.elioo.analytics.core.tenancy.TenantDirectory;
import com.elioo.analytics.core.util.Ids;
import com.elioo.analytics.integration.TestTenancy;
import com.elioo.analytics.integration.messaging.AbstractMessagingIntegrationTest;

/**
 * Removing a removed tenant's data (P52, R19) on real Postgres, as {@code app_analytics}, and a real Kafka broker.
 * The registry's record of a removed tenant is sent to {@code platform.tenant.v1} as the registry writes it (key,
 * value and headers, {@code TenantEvents}) while the directory already holds the tenant as removed, as it does once
 * its own reader has the record: the listener's container, with the kit's tenant interceptor on it, hands it to the
 * listener, and the rows of the tenant are gone from raw, the source table and the report, while the other tenant's
 * stay, and nothing reaches the dead-letter topic. The listener's own decisions (another state, the same record
 * twice) are asked of it directly. The tests' superuser connection counts the rows, so the policy hides nothing from
 * it. Only in a service with tenancy.
 */
@DisplayName("Tenant removal")
class TenantRemovedIntegrationTest extends AbstractMessagingIntegrationTest {

    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final long SEND_SECONDS = 10;
    /** How long a read of the dead-letter topic polls for the test's record. */
    private static final Duration READ = Duration.ofSeconds(2);

    @Autowired
    private TenantRemovedListener listener;

    @Autowired
    private RefreshReportUseCase refresh;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    private TenantDirectory directory;

    @Value("${spring.application.name}")
    private String service;

    private final RawRows raw = new RawRows(POSTGRES.getJdbcUrl(), TestTenancy.defaultTenant().orElse(null));

    private String deadLetterTopic;

    /** The analytics base's tables (EMPTIED_TABLES), emptied here too; then two tenants' bookings, refreshed. */
    @BeforeEach
    void twoTenantsHaveBookings() {
        for (String table : EMPTIED_TABLES) {
            testData.sql("DELETE FROM " + table).then().block();
        }
        ensureTopic(TenantRemovedListener.TOPIC, true);
        deadLetterTopic = TopicName.deadLetter(service, TenantRemovedListener.TOPIC);
        ensureTopic(deadLetterTopic, false);
        raw.forTenant("alpha").appointment(UUID.randomUUID(), DOCTOR_A, "CONFIRMED", DEC_10_9AM);
        raw.forTenant("alpha").appointment(UUID.randomUUID(), DOCTOR_A, "CONFIRMED", DEC_10_9AM);
        raw.forTenant("north-clinic").appointment(UUID.randomUUID(), DOCTOR_B, "CONFIRMED", DEC_10_9AM);
        raw.forTenant("north-clinic").appointment(UUID.randomUUID(), DOCTOR_A, "CONFIRMED",
                DEC_10_9AM.plusSeconds(86_400));
        refresh.refresh().block();
        assertThat(rowsOf("north-clinic")).as("north-clinic before").isEqualTo(2 + 2 + 2);
        assertThat(rowsOf("alpha")).as("alpha before").isEqualTo(2 + 2 + 1);
    }

    /** The context is shared with other tests: north-clinic is active again, newer than any removal a test applied. */
    @AfterEach
    void northClinicIsActiveAgain() {
        directory.apply("north-clinic", tenantJson("north-clinic", "active", Instant.now()));
    }

    /** A tenant's record as the registry writes it ({@code TenantJson.event}): the contract's fields, in its order. */
    private static String tenantJson(String id, String status, Instant updatedAt) {
        return """
                {"id": "%s", "name": "%s", "modes": ["organization"],
                 "identity": {"realm": null, "organizationId": null, "clientIds": []},
                 "hosts": [], "placements": {}, "status": "%s", "plan": "standard",
                 "offboarding": {"exportRequired": false, "graceDays": 0, "dataRetentionDays": 0, "auditRetention": "with-data"},
                 "limits": {"requestsPerSecond": 10}, "updatedAt": "%s"}
                """.formatted(id, id, status, updatedAt);
    }

    private static ConsumerRecord<String, String> tenantRecord(String id, String status) {
        return new ConsumerRecord<>(TenantRemovedListener.TOPIC, 0, 0L, id, tenantJson(id, status, Instant.now()));
    }

    /**
     * The directory holds {@code slug} as removed, then the registry's record of the removal is sent: key the slug,
     * value the record, the CloudEvents headers and, when {@code withTenantHeader}, {@code tenant-id} (the registry
     * always writes it; a record without it is the case a reader must survive too). Returns the record's event id.
     */
    private String removed(String slug, boolean withTenantHeader) {
        String value = tenantJson(slug, "removed", Instant.now());
        directory.apply(slug, value);
        String eventId = Ids.newId().toString();
        ProducerRecord<String, String> record = new ProducerRecord<>(TenantRemovedListener.TOPIC, slug, value);
        header(record, CloudEventHeaders.SPEC_VERSION, "1.0");
        header(record, CloudEventHeaders.ID, eventId);
        header(record, CloudEventHeaders.TYPE, "platform.tenant.removed");
        header(record, CloudEventHeaders.SOURCE, "/tenant-registry");
        header(record, CloudEventHeaders.TIME, Instant.now().toString());
        header(record, CloudEventHeaders.CONTENT_TYPE, "application/json");
        if (withTenantHeader) {
            header(record, CloudEventHeaders.TENANT_ID, slug);
        }
        kafkaTemplate.send(record).orTimeout(SEND_SECONDS, TimeUnit.SECONDS).join();
        return eventId;
    }

    private static void header(ProducerRecord<String, String> record, String name, String value) {
        record.headers().add(name, value.getBytes(StandardCharsets.UTF_8));
    }

    /** The dead letters of the record whose event id is {@code eventId}. */
    private List<ConsumerRecord<String, String>> deadLettersOf(String eventId) {
        return consumeAll(deadLetterTopic, 1, READ).stream().filter(letter -> {
            Header id = letter.headers().lastHeader(CloudEventHeaders.ID);
            return id != null && eventId.equals(new String(id.value(), StandardCharsets.UTF_8));
        }).toList();
    }

    /** The tenant's rows in raw (appointments), in the source table and in the report, as the superuser counts them. */
    private long rowsOf(String tenant) {
        return count(RawRows.APPOINTMENT, tenant) + count(SOURCE_ROWS, tenant)
                + count(REPORT, tenant);
    }

    private long count(String table, String tenant) {
        return testData.sql("SELECT count(*) AS n FROM " + table + " WHERE tenant_id = :tenant").bind("tenant", tenant)
                .map(row -> row.get("n", Long.class)).one().block();
    }

    /** Waits until the tenant's rows are gone or the record is dead-lettered, then asks for the first only. */
    private void assertRemovedThroughTheContainer(String eventId, long alpha) {
        await().atMost(WAIT).until(() -> rowsOf("north-clinic") == 0 || !deadLettersOf(eventId).isEmpty());
        assertThat(deadLettersOf(eventId)).as("dead letters on " + deadLetterTopic).isEmpty();
        assertThat(count(RawRows.APPOINTMENT, "north-clinic")).as("raw").isZero();
        assertThat(count(SOURCE_ROWS, "north-clinic")).as("source").isZero();
        assertThat(count(REPORT, "north-clinic")).as("report").isZero();
        assertThat(rowsOf("alpha")).as("alpha is untouched").isEqualTo(alpha);
    }

    @Test
    @DisplayName("the registry's record of a removed tenant, through Kafka, deletes its rows from raw, the source "
            + "table and the report; the others' stay, and nothing is dead-lettered")
    void removedTenantRowsAreDeleted() {
        long alpha = rowsOf("alpha");

        String eventId = removed("north-clinic", true);

        assertRemovedThroughTheContainer(eventId, alpha);
        refresh.refresh().block();
        assertThat(rowsOf("north-clinic")).as("a refresh does not bring it back").isZero();
        assertThat(rowsOf("alpha")).isEqualTo(alpha);
    }

    @Test
    @DisplayName("the same record without a tenant-id header, through Kafka, deletes the rows too, not dead-lettered")
    void removedWithoutATenantHeaderIsApplied() {
        long alpha = rowsOf("alpha");

        String eventId = removed("north-clinic", false);

        assertRemovedThroughTheContainer(eventId, alpha);
    }

    @Test
    @DisplayName("a tenant that is suspended, or in any other state but removed, keeps its rows")
    void suspendedTenantRowsStay() {
        long northClinic = rowsOf("north-clinic");

        for (String status : new String[] {"suspended", "offboarding", "active", "provisioning"}) {
            listener.on(tenantRecord("north-clinic", status));
        }

        assertThat(rowsOf("north-clinic")).isEqualTo(northClinic);
    }

    @Test
    @DisplayName("a view in raw with a tenant_id, readable by the app, is not deleted from: the tables are, and the "
            + "removal runs")
    void aViewWithATenantColumnIsSkipped() {
        long alpha = rowsOf("alpha");
        testData.sql("CREATE VIEW raw.tenant_removal_probe AS SELECT tenant_id FROM " + RawRows.APPOINTMENT).then().block();
        testData.sql("GRANT SELECT ON raw.tenant_removal_probe TO app_analytics").then().block();
        try {
            listener.on(tenantRecord("north-clinic", "removed"));
        } finally {
            testData.sql("DROP VIEW raw.tenant_removal_probe").then().block();
        }

        assertThat(rowsOf("north-clinic")).isZero();
        assertThat(rowsOf("alpha")).isEqualTo(alpha);
    }

    @Test
    @DisplayName("the same record twice, the topic read again, deletes nothing more and fails nothing")
    void removedTwiceIsHarmless() {
        long alpha = rowsOf("alpha");
        listener.on(tenantRecord("north-clinic", "removed"));

        listener.on(tenantRecord("north-clinic", "removed"));

        assertThat(rowsOf("north-clinic")).isZero();
        assertThat(rowsOf("alpha")).isEqualTo(alpha);
    }
}

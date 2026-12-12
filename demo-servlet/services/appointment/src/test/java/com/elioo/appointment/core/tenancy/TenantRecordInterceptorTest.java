package com.elioo.appointment.core.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.appointment.core.messaging.CloudEventHeaders;

/**
 * Which records the tenant interceptor binds, passes or refuses (P51, T§5.7). A record of a platform topic
 * ({@value TenantRecordInterceptor#PLATFORM_TOPIC_PREFIX}*) is about a tenant, not data inside one: it passes with no
 * tenant bound, whatever its header says and whatever the directory holds. A service topic's record keeps every check.
 * The tenant bound on the test's thread is read through {@code TenantContext}'s public reader ({@link BoundTenant}, one
 * per stack: the stacks hand it out in different shapes).
 */
@DisplayName("TenantRecordInterceptor")
class TenantRecordInterceptorTest {

    private static final String PLATFORM_TOPIC = "platform.tenant.v1";
    private static final String SERVICE_TOPIC = "appointment.appointment.v1";

    private final TenantDirectory directory = new TenantDirectory();
    private final TenantRecordInterceptor interceptor = new TenantRecordInterceptor(() -> directory);

    /** Nothing a test bound stays on the test thread. */
    @AfterEach
    void unbind() {
        interceptor.clearThreadState(null);
    }

    private void tenant(String id, String status) {
        directory.apply(id, """
                {"id": "%s", "name": "%s", "status": "%s", "modes": ["organization"],
                 "identity": {"realm": null, "organizationId": null, "clientIds": []},
                 "hosts": [], "placements": {},
                 "offboarding": {"exportRequired": false, "graceDays": 0, "dataRetentionDays": 0, "auditRetention": "with-data"},
                 "plan": "standard", "limits": {"requestsPerSecond": 10}, "updatedAt": "2026-12-09T10:00:00Z"}
                """.formatted(id, id, status));
    }

    private static ConsumerRecord<String, String> record(String topic, String key, String tenantHeader) {
        ConsumerRecord<String, String> record = new ConsumerRecord<>(topic, 0, 0L, key, "{}");
        if (tenantHeader != null) {
            record.headers().add(CloudEventHeaders.TENANT_ID, tenantHeader.getBytes(StandardCharsets.UTF_8));
        }
        return record;
    }

    @Test
    @DisplayName("a service topic's record of an active tenant is bound until the record is done")
    void aServiceTopicRecordIsBound() {
        tenant("beta", "active");
        ConsumerRecord<String, String> record = record(SERVICE_TOPIC, "beta:" + UUID.randomUUID(), "beta");

        assertThat(interceptor.intercept(record, null)).isSameAs(record);
        assertThat(BoundTenant.onThisThread()).isEqualTo("beta");

        interceptor.afterRecord(record, null);
        assertThat(BoundTenant.onThisThread()).isNull();
    }

    @Test
    @DisplayName("a platform topic's record without a tenant-id header passes, and no tenant is bound")
    void aPlatformTopicRecordPassesWithoutATenant() {
        ConsumerRecord<String, String> record = record(PLATFORM_TOPIC, "beta", null);

        assertThat(interceptor.intercept(record, null)).isSameAs(record);
        assertThat(BoundTenant.onThisThread()).isNull();
    }

    @Test
    @DisplayName("a platform topic's record of a tenant the directory holds as removed passes, and no tenant is bound")
    void aPlatformTopicRecordOfARemovedTenantPasses() {
        tenant("beta", "removed");
        ConsumerRecord<String, String> record = record(PLATFORM_TOPIC, "beta", "beta");

        assertThat(interceptor.intercept(record, null)).isSameAs(record);
        assertThat(BoundTenant.onThisThread()).isNull();
    }

    @Test
    @DisplayName("a service topic's record of a tenant the directory holds as removed is still refused")
    void aServiceTopicRecordOfARemovedTenantIsStillRefused() {
        tenant("beta", "removed");
        ConsumerRecord<String, String> record = record(SERVICE_TOPIC, "beta:" + UUID.randomUUID(), "beta");

        assertThatThrownBy(() -> interceptor.intercept(record, null)).isInstanceOf(RemovedTenantException.class);
        assertThat(BoundTenant.onThisThread()).isNull();
    }

    @Test
    @DisplayName("a binding an earlier record left behind is cleared before a platform topic's record passes unbound")
    void aStaleBindingIsClearedBeforeAPlatformRecord() {
        tenant("beta", "active");
        interceptor.intercept(record(SERVICE_TOPIC, "beta:" + UUID.randomUUID(), "beta"), null);
        assertThat(BoundTenant.onThisThread()).as("bound, and no afterRecord came").isEqualTo("beta");
        ConsumerRecord<String, String> platform = record(PLATFORM_TOPIC, "beta", "beta");

        assertThat(interceptor.intercept(platform, null)).isSameAs(platform);
        assertThat(BoundTenant.onThisThread()).isNull();
    }
}

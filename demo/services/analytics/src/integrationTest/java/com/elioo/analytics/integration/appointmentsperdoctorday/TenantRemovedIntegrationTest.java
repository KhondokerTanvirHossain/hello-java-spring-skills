package com.elioo.analytics.integration.appointmentsperdoctorday;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.elioo.analytics.appointmentsperdoctorday.adapter.in.messaging.TenantRemovedListener;
import com.elioo.analytics.appointmentsperdoctorday.application.port.in.RefreshReportUseCase;

/**
 * Removing a removed tenant's data (P52, R19) on real Postgres, as {@code app_analytics}: the listener is handed the
 * records the registry writes to {@code platform.tenant.v1} (the container is not started here, so the record is the
 * test's), and the rows of the tenant are gone from raw, the source table and the report, while the other tenant's stay.
 * The tests' superuser connection counts the rows, so the policy hides nothing from it. Only in a service with tenancy.
 */
@DisplayName("Tenant removal")
class TenantRemovedIntegrationTest extends AbstractAnalyticsIntegrationTest {

    @Autowired
    private TenantRemovedListener listener;

    @Autowired
    private RefreshReportUseCase refresh;

    @BeforeEach
    void twoTenantsHaveBookings() {
        raw.forTenant("alpha").appointment(UUID.randomUUID(), DOCTOR_A, "CONFIRMED", DEC_10_9AM);
        raw.forTenant("alpha").appointment(UUID.randomUUID(), DOCTOR_A, "CONFIRMED", DEC_10_9AM);
        raw.forTenant("north-clinic").appointment(UUID.randomUUID(), DOCTOR_B, "CONFIRMED", DEC_10_9AM);
        raw.forTenant("north-clinic").appointment(UUID.randomUUID(), DOCTOR_A, "CONFIRMED", DEC_10_9AM.plusSeconds(86_400));
        refresh.refresh().block();
        assertThat(rowsOf("north-clinic")).as("north-clinic before").isEqualTo(2 + 2 + 2);
        assertThat(rowsOf("alpha")).as("alpha before").isEqualTo(2 + 2 + 1);
    }

    private static ConsumerRecord<String, String> tenantRecord(String id, String status) {
        String json = """
                {"id": "%s", "name": "%s", "status": "%s", "modes": ["organization"],
                 "identity": {"realm": null, "organizationId": null, "clientIds": []},
                 "hosts": [], "placements": {}, "plan": "standard", "limits": {"requestsPerSecond": 10},
                 "updatedAt": "2026-12-09T10:00:00Z"}
                """.formatted(id, id, status);
        return new ConsumerRecord<>(TenantRemovedListener.TOPIC, 0, 0L, id, json);
    }

    /** The tenant's rows in raw (appointments), in the source table and in the report, as the superuser counts them. */
    private long rowsOf(String tenant) {
        return count("raw.appointment_appointment", tenant) + count("report.appointments_per_doctor_day_src", tenant)
                + count(REPORT, tenant);
    }

    private long count(String table, String tenant) {
        return testData.sql("SELECT count(*) AS n FROM " + table + " WHERE tenant_id = :tenant").bind("tenant", tenant)
                .map(row -> row.get("n", Long.class)).one().block();
    }

    @Test
    @DisplayName("a removed tenant's rows are deleted from raw, the source table and the report; the others' stay")
    void removedTenantRowsAreDeleted() {
        long alpha = rowsOf("alpha");

        listener.on(tenantRecord("north-clinic", "removed"));

        assertThat(count("raw.appointment_appointment", "north-clinic")).as("raw").isZero();
        assertThat(count("report.appointments_per_doctor_day_src", "north-clinic")).as("source").isZero();
        assertThat(count(REPORT, "north-clinic")).as("report").isZero();
        assertThat(rowsOf("alpha")).as("alpha is untouched").isEqualTo(alpha);
        refresh.refresh().block();
        assertThat(rowsOf("north-clinic")).as("a refresh does not bring it back").isZero();
        assertThat(rowsOf("alpha")).isEqualTo(alpha);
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
    @DisplayName("the same record twice, the topic read again, deletes nothing more and fails nothing")
    void removedTwiceIsHarmless() {
        long alpha = rowsOf("alpha");
        listener.on(tenantRecord("north-clinic", "removed"));

        listener.on(tenantRecord("north-clinic", "removed"));

        assertThat(rowsOf("north-clinic")).isZero();
        assertThat(rowsOf("alpha")).isEqualTo(alpha);
    }
}

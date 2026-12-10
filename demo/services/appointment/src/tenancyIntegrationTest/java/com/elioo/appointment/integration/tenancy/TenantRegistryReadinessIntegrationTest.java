package com.elioo.appointment.integration.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;

import com.elioo.appointment.core.tenancy.TenantDirectory;
import com.elioo.appointment.core.tenancy.TenantRecord;
import com.elioo.appointment.core.tenancy.TenantStatus;
import com.elioo.appointment.integration.AbstractIntegrationTest;

/**
 * The layer's test seam (P51, R14): the service starts with the directory read from
 * {@code tenancy/test-tenants.json}, so {@code tenantRegistry} is up without a broker and the six example tenants
 * are there for every test.
 */
@DisplayName("Tenant registry readiness from the test tenants file")
class TenantRegistryReadinessIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private TenantDirectory directory;

    @Autowired
    @Qualifier("tenantRegistry")
    private HealthIndicator tenantRegistry;

    @Value("${management.endpoint.health.group.readiness.include}")
    private String readinessGroup;

    @Test
    @DisplayName("tenantRegistry is up with the six test tenants, and the readiness group includes it")
    void readinessComesUpFromTheFile() {
        assertThat(tenantRegistry.health().getStatus()).isEqualTo(Status.UP);
        assertThat(tenantRegistry.health().getDetails()).containsEntry("tenants", 6);
        assertThat(readinessGroup.split(",")).contains("readinessState", "tenantRegistry");
    }

    @Test
    @DisplayName("the test tenants have the placements and states the tenancy tests rely on")
    void testTenantsAreTheTablesOnes() {
        assertThat(directory.find("alpha")).get().extracting(TenantRecord::status).isEqualTo(TenantStatus.ACTIVE);
        assertThat(directory.find("gamma")).get().extracting(TenantRecord::status).isEqualTo(TenantStatus.SUSPENDED);
        assertThat(directory.find("omega")).get().extracting(TenantRecord::status).isEqualTo(TenantStatus.PROVISIONING);
        assertThat(directory.find("north-clinic").flatMap(tenant -> tenant.placementFor("appointment")))
                .hasValueSatisfying(placement -> {
                    assertThat(placement.database()).isEqualTo("shared-1");
                    assertThat(placement.schema()).isEqualTo("t_north_clinic");
                });
        assertThat(directory.find("delta").flatMap(tenant -> tenant.placementFor("appointment")))
                .hasValueSatisfying(placement -> {
                    assertThat(placement.database()).isEqualTo("own-1");
                    assertThat(placement.schema()).isEqualTo("t_delta");
                });
    }
}

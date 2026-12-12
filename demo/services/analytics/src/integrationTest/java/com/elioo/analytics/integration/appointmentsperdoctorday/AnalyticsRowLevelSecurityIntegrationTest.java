package com.elioo.analytics.integration.appointmentsperdoctorday;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.transaction.ReactiveTransactionManager;

import com.elioo.analytics.appointmentsperdoctorday.application.port.in.RefreshReportUseCase;
import com.elioo.analytics.core.tenancy.TenantDatabases;
import com.elioo.analytics.core.tenancy.TenantMigrationPlan;
import com.elioo.analytics.core.tenancy.TenantR2dbcTransactionManager;
import com.elioo.analytics.core.tenancy.TenantRoutingConnectionFactory;
import com.elioo.analytics.integration.security.TestJwts;

/**
 * Row-level security on the analytics database (P52, R11, R18), through the service's real routes, as
 * {@code app_analytics}. The report query names no tenant: the rows a caller gets are the rows the policy lets its
 * {@code app.tenant} see. Two tenants have bookings on days and with doctors of their own, in raw and, after the refresh,
 * in the report. Only in a service with tenancy.
 */
@DisplayName("Analytics row-level security")
class AnalyticsRowLevelSecurityIntegrationTest extends AbstractAnalyticsIntegrationTest {

    private static final String VIEWER_URI = "/api/v1/analytics/analytics-viewer/appointments-per-doctor-day";
    private static final String ADMIN_URI = "/api/v1/analytics/analytics-admin/appointments-per-doctor-day";
    private static final String RANGE = "?from=2026-12-01&to=2026-12-31";
    private static final String DEC_11 = "2026-12-11";

    @Autowired
    private RefreshReportUseCase refresh;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private Environment environment;

    @BeforeEach
    void twoTenantsHaveBookings() {
        raw.forTenant("alpha").appointment(UUID.randomUUID(), DOCTOR_A, "CONFIRMED", DEC_10_9AM);
        raw.forTenant("north-clinic").appointment(UUID.randomUUID(), DOCTOR_B, "CONFIRMED", DEC_10_9AM.plusSeconds(86_400));
        refresh.refresh().block();
    }

    private static String viewer(String tenant) {
        return TestJwts.tenantToken("viewer-" + tenant, tenant, "organization", "ANALYTICS-VIEWER");
    }

    /** A platform admin: its token names no tenant, as the admin route needs. */
    private static String admin() {
        return TestJwts.untenanted("admin-1", "ANALYTICS-ADMIN");
    }

    @Test
    @DisplayName("the refresh keeps both tenants' rows apart, in the report as in raw")
    void bothTenantsAreInTheReport() {
        assertThat(testData.sql("SELECT tenant_id || ' ' || day || ' ' || doctor_id AS r FROM " + REPORT + " ORDER BY tenant_id")
                .map(row -> row.get("r", String.class)).all().collectList().block())
                .containsExactly("alpha 2026-12-10 " + DOCTOR_A, "north-clinic 2026-12-11 " + DOCTOR_B);
    }

    /**
     * Only the rows are searched for tenant B, never the whole body: the body's {@code meta.timestamp} holds today's
     * date, which on 2026-12-11 is tenant B's day.
     */
    @Test
    @DisplayName("a viewer of tenant A gets no row of tenant B: not its day, not its doctor")
    void viewerOfTenantAGetsNoRowOfTenantB() {
        for (String uri : new String[] {VIEWER_URI + RANGE, VIEWER_URI + RANGE + "&doctorId=" + DOCTOR_B}) {
            webTestClient.get().uri(uri)
                    .headers(headers -> headers.setBearerAuth(viewer("alpha")))
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.data[?(@.doctorId == '" + DOCTOR_B + "')]").doesNotExist()
                    .jsonPath("$.data[?(@.day == '" + DEC_11 + "')]").doesNotExist()
                    .jsonPath("$.data[?(@.tenantId == 'north-clinic')]").doesNotExist()
                    .jsonPath("$.data[*].tenantId").doesNotExist();
        }
        webTestClient.get().uri(VIEWER_URI + RANGE)
                .headers(headers -> headers.setBearerAuth(viewer("alpha")))
                .exchange()
                .expectBody()
                .jsonPath("$.data.length()").isEqualTo(1)
                .jsonPath("$.data[0].doctorId").isEqualTo(DOCTOR_A.toString())
                .jsonPath("$.data[0].day").isEqualTo("2026-12-10");
        webTestClient.get().uri(VIEWER_URI + RANGE + "&doctorId=" + DOCTOR_B)
                .headers(headers -> headers.setBearerAuth(viewer("alpha")))
                .exchange()
                .expectBody().jsonPath("$.data.length()").isEqualTo(0);
        webTestClient.get().uri(VIEWER_URI + RANGE)
                .headers(headers -> headers.setBearerAuth(viewer("north-clinic")))
                .exchange()
                .expectBody()
                .jsonPath("$.data.length()").isEqualTo(1)
                .jsonPath("$.data[0].doctorId").isEqualTo(DOCTOR_B.toString());
    }

    @Test
    @DisplayName("a viewer whose token names no tenant is refused: admission answers 401 AUTH_REQUIRED before the service's own 403")
    void viewerWithoutTenantIsRefused() {
        webTestClient.get().uri(VIEWER_URI + RANGE)
                .headers(headers -> headers.setBearerAuth(TestJwts.untenanted("viewer-x", "ANALYTICS-VIEWER")))
                .exchange()
                .expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.error.code").isEqualTo("AUTH_REQUIRED");
    }

    @Test
    @DisplayName("an admin sees every tenant's rows, each with its tenantId")
    void adminSeesAllTenantsWithTenantIds() {
        webTestClient.get().uri(ADMIN_URI + RANGE)
                .headers(headers -> headers.setBearerAuth(admin()))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.data.length()").isEqualTo(2)
                .jsonPath("$.data[0].tenantId").isEqualTo("alpha")
                .jsonPath("$.data[0].doctorId").isEqualTo(DOCTOR_A.toString())
                .jsonPath("$.data[1].tenantId").isEqualTo("north-clinic")
                .jsonPath("$.data[1].doctorId").isEqualTo(DOCTOR_B.toString());
    }

    @Test
    @DisplayName("an admin whose token names a tenant is refused on the platform route: 403 AUTH_FORBIDDEN, with or without tenantId")
    void adminWithATenantIsRefused() {
        for (String uri : new String[] {ADMIN_URI + RANGE, ADMIN_URI + RANGE + "&tenantId=north-clinic"}) {
            webTestClient.get().uri(uri)
                    .headers(headers -> headers.setBearerAuth(
                            TestJwts.tenantToken("admin-alpha", "alpha", "organization", "ANALYTICS-ADMIN")))
                    .exchange()
                    .expectStatus().isForbidden()
                    .expectBody()
                    .jsonPath("$.error.code").isEqualTo("AUTH_FORBIDDEN")
                    .jsonPath("$.data").doesNotExist();
        }
    }

    @Test
    @DisplayName("an admin can ask for one tenant, and a name that is no slug is 400")
    void adminCanFilterOneTenant() {
        webTestClient.get().uri(ADMIN_URI + RANGE + "&tenantId=north-clinic")
                .headers(headers -> headers.setBearerAuth(admin()))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.data.length()").isEqualTo(1)
                .jsonPath("$.data[0].tenantId").isEqualTo("north-clinic");
        webTestClient.get().uri(ADMIN_URI + RANGE + "&tenantId=*")
                .headers(headers -> headers.setBearerAuth(admin()))
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody().jsonPath("$.error.code").isEqualTo("FIELD_INVALID");
    }

    @Test
    @DisplayName("R18: identity-only tenancy: no tenant pools, no routing connection factory, no tenant transaction manager, and the relay is off")
    void identityOnlyTenancyHasNoTenantDataPath() {
        assertThat(context.getBeanNamesForType(TenantDatabases.class)).as("tenant pools").isEmpty();
        assertThat(context.getBeanNamesForType(TenantRoutingConnectionFactory.class)).as("routing ConnectionFactory").isEmpty();
        assertThat(context.getBeanNamesForType(TenantMigrationPlan.class)).as("tenant migrate plan").isEmpty();
        assertThat(context.getBeanNamesForType(TenantR2dbcTransactionManager.class)).as("tenant transaction manager").isEmpty();
        assertThat(context.getBean(ReactiveTransactionManager.class)).isNotInstanceOf(TenantR2dbcTransactionManager.class);
        assertThat(environment.getProperty("elioo.tenancy.isolation")).isEqualTo("rls");
        assertThat(environment.getProperty("elioo.messaging.relay.enabled")).as("the outbox relay: nothing is published").isEqualTo("false");
    }
}

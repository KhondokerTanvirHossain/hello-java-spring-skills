package com.elioo.appointment.integration.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import com.elioo.appointment.core.filters.HeaderNames;
import com.elioo.appointment.core.filters.MDCKeys;
import com.elioo.appointment.core.tenancy.TenantDirectory;
import com.elioo.appointment.integration.AbstractIntegrationTest;
import com.elioo.appointment.integration.LogLines;
import com.elioo.appointment.integration.TestTraceparents;
import com.elioo.appointment.integration.security.TestJwts;

import tools.jackson.databind.JsonNode;

/**
 * Request admission over HTTP (P51, R3, R5): the status and the problem's {@code code} for every outcome, the
 * {@code Retry-After} of a tenant that is not ready, and what a platform route binds. The tenants come from the test
 * directory file (alpha, beta, north-clinic, delta active; gamma suspended; omega provisioning) and five more added
 * here. The reactive stack's test of the same name asks the same questions and expects the same answers.
 */
@DisplayName("Tenant admission")
@ExtendWith(OutputCaptureExtension.class)
@Import(TenantProbeRoute.class)
@TestPropertySource(properties = "elioo.test.context=tenant-admission")
class TenantAdmissionIntegrationTest extends AbstractIntegrationTest {

    private static final String TENANT_PATH = TenantProbeRoute.TENANT_PATH;
    private static final String PLATFORM_PATH = TenantProbeRoute.PLATFORM_PATH;

    @Autowired
    private TenantDirectory directory;

    private void tenant(String id, String status, String modes, String realm, String placementContext) {
        directory.apply(id, """
                {"id": "%s", "status": "%s", "modes": [%s],
                 "identity": {"realm": %s, "organizationId": null, "clientIds": []},
                 "hosts": [], "placements": {"%s": {"database": "shared-1", "schema": "t_%s"}},
                 "offboarding": {"exportRequired": false, "graceDays": 0, "dataRetentionDays": 0, "auditRetention": "with-data"},
                 "plan": "standard", "limits": {"requestsPerSecond": 10}, "updatedAt": "2026-12-08T09:00:00Z"}
                """.formatted(id, status, modes, realm == null ? "null" : "\"" + realm + "\"", placementContext, id));
    }

    @BeforeEach
    void moreTenants() {
        tenant("retired", "removed", "\"organization\"", null, "appointment");
        tenant("leaving", "offboarding", "\"organization\"", null, "appointment");
        tenant("drifted", "active", "\"realm\"", "t-elsewhere", "appointment");
        tenant("unplaced", "active", "\"organization\"", null, "another-context");
    }

    private void expectRefused(String token, int status, String code) {
        restTestClient.get().uri(TENANT_PATH)
                .headers(headers -> {
                    if (token != null) {
                        headers.setBearerAuth(token);
                    }
                })
                .exchange()
                .expectStatus().isEqualTo(status)
                .expectBody()
                .jsonPath("$.success").isEqualTo(false)
                .jsonPath("$.error.code").isEqualTo(code);
    }

    @Test
    @DisplayName("a caller with no tenant is 401 AUTH_REQUIRED, with a token that names none or with no token")
    void noTenantIs401() {
        expectRefused(TestJwts.untenanted("user-a", "KIT-A"), 401, "AUTH_REQUIRED");
        expectRefused(null, 401, "AUTH_REQUIRED");
    }

    @Test
    @DisplayName("a tenant the directory does not hold is 503 TENANT_NOT_READY")
    void unknownTenantIsNotReady() {
        expectRefused(TestJwts.tenantToken("user-a", "ghost", "organization", "KIT-A"), 503, "TENANT_NOT_READY");
    }

    @Test
    @DisplayName("a removed tenant is 401 AUTH_REQUIRED")
    void removedIs401() {
        expectRefused(TestJwts.tenantToken("user-a", "retired", "organization", "KIT-A"), 401, "AUTH_REQUIRED");
    }

    @Test
    @DisplayName("a suspended tenant is 403 TENANT_SUSPENDED")
    void suspendedIs403Suspended() {
        expectRefused(TestJwts.tenantToken("user-a", "gamma", "realm", "KIT-A"), 403, "TENANT_SUSPENDED");
    }

    @Test
    @DisplayName("an offboarding tenant is 403 TENANT_SUSPENDED")
    void offboardingIs403Suspended() {
        expectRefused(TestJwts.tenantToken("user-a", "leaving", "organization", "KIT-A"), 403, "TENANT_SUSPENDED");
    }

    @Test
    @DisplayName("a provisioning tenant is 503 TENANT_NOT_READY")
    void provisioningIsNotReady() {
        expectRefused(TestJwts.tenantToken("user-a", "omega", "realm", "KIT-A"), 503, "TENANT_NOT_READY");
    }

    @Test
    @DisplayName("a mode the tenant does not use is 403 TENANT_MODE_MISMATCH")
    void modeMismatchIs403() {
        expectRefused(TestJwts.tenantToken("user-a", "beta", "api-client", "KIT-A"), 403, "TENANT_MODE_MISMATCH");
        expectRefused(TestJwts.tenantToken("user-a", "north-clinic", "realm", "KIT-A"), 403, "TENANT_MODE_MISMATCH");
    }

    @Test
    @DisplayName("a realm token minted by another tenant's realm is 401 AUTH_REQUIRED")
    void realmIssuerMismatchIs401() {
        expectRefused(TestJwts.tenantToken("user-a", "drifted", "realm", "KIT-A"), 401, "AUTH_REQUIRED");
    }

    @Test
    @EnabledIf(value = "com.elioo.appointment.integration.TestTenancy#placesTenants",
            disabledReason = "Identity-only tenancy (isolation=rls) needs no placement: RlsIsolationIntegrationTest (R20)")
    @DisplayName("an active tenant with no placement for this service is 503 TENANT_NOT_READY")
    void missingPlacementIsNotReady() {
        expectRefused(TestJwts.tenantToken("user-a", "unplaced", "organization", "KIT-A"), 503, "TENANT_NOT_READY");
    }

    @Test
    @DisplayName("a service token is 401 on a tenant route, with a tenant or without one (R5)")
    void serviceTokenOnTenantRouteIs401() {
        expectRefused(TestJwts.serviceToken("svc-a"), 401, "AUTH_REQUIRED");
        expectRefused(TestJwts.tenantToken("svc-a", "alpha", "organization", TestJwts.SERVICE_ROLE), 401, "AUTH_REQUIRED");
        expectRefused(TestJwts.tenantToken("svc-a", "alpha", "organization", TestJwts.SERVICE_ROLE, "KIT-A"), 401, "AUTH_REQUIRED");
    }

    @Test
    @DisplayName("a service token's tenant is on no log line and in no baggage, even on a platform route")
    void serviceTokenTenantIsNotLogged(CapturedOutput output) {
        String traceId = TestTraceparents.newTraceId();

        restTestClient.get().uri(PLATFORM_PATH)
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.tenantToken("svc-a", "alpha", "organization", TestJwts.SERVICE_ROLE));
                    headers.set(HeaderNames.TRACEPARENT, TestTraceparents.header(traceId, true));
                    headers.set(HeaderNames.BAGGAGE, "tenantId=beta");
                })
                .exchange()
                .expectStatus().isOk();

        // the response line is written after the client has its answer: wait for the handler line, which is written before it
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(handlerLines(output, traceId)).hasSize(1));
        assertThat(handlerLines(output, traceId)).singleElement().satisfies(line -> {
            assertThat(line.path(MDCKeys.USER_ID).asString()).as("the service's own subject is logged").isEqualTo("svc-a");
            assertThat(line.path(MDCKeys.TENANT_ID).isMissingNode()).as("tenantId on the handler line").isTrue();
        });
        assertThat(LogLines.withTraceId(output, traceId)).allSatisfy(line ->
                assertThat(line.path(MDCKeys.TENANT_ID).isMissingNode()).as("tenantId on %s", line.path("message").asString()).isTrue());
    }

    private static List<JsonNode> handlerLines(CapturedOutput output, String traceId) {
        return LogLines.withTraceId(output, traceId).stream()
                .filter(line -> TenantProbeRoute.LOG_MESSAGE.equals(line.path("message").asString()))
                .toList();
    }

    @Test
    @DisplayName("an active tenant is admitted, and its id is bound for the handler, in every mode it uses")
    void activeTenantIsAdmitted() {
        for (String token : List.of(
                TestJwts.tenantToken("user-a", "alpha", "organization", "KIT-A"),
                TestJwts.tenantToken("user-a", "alpha", "realm", "KIT-A"),
                TestJwts.tenantToken("user-a", "alpha", "api-client", "KIT-A"))) {
            restTestClient.get().uri(TENANT_PATH)
                    .headers(headers -> headers.setBearerAuth(token))
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.tenant").isEqualTo("alpha");
        }
    }

    @Test
    @DisplayName("TENANT_NOT_READY carries Retry-After: 5; the other tenant refusals carry none")
    void notReadyCarriesRetryAfter5() {
        restTestClient.get().uri(TENANT_PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.tenantToken("user-a", "ghost", "organization", "KIT-A")))
                .exchange()
                .expectStatus().isEqualTo(503)
                .expectHeader().valueEquals("Retry-After", "5");
        restTestClient.get().uri(TENANT_PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.tenantToken("user-a", "gamma", "realm", "KIT-A")))
                .exchange()
                .expectStatus().isForbidden()
                .expectHeader().doesNotExist("Retry-After");
    }

    @Test
    @DisplayName("a platform route needs no tenant and no token")
    void platformRouteNeedsNoTenant() {
        restTestClient.get().uri(PLATFORM_PATH)
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.tenant").isEqualTo("none");
    }

    @Test
    @DisplayName("a platform route binds no tenant, even for a caller that has one")
    void platformRouteBindsNoTenantEvenWithOne() {
        restTestClient.get().uri(PLATFORM_PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.tenantToken("user-a", "alpha", "organization", "KIT-A")))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.tenant").isEqualTo("none");
    }
}

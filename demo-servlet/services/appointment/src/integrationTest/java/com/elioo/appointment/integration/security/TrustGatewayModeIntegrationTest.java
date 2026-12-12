package com.elioo.appointment.integration.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIf;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import com.elioo.appointment.integration.AbstractIntegrationTest;

/** trust-gateway mode (demos, PoCs): identity is read from a header the gateway sets (decided: D4). */
@DisplayName("Security, trust-gateway mode")
@Import(WhoAmIRoute.class)
// The gateway's header names no tenant, so a service that serves tenants (P51) has no caller for its tenant routes in
// this mode: tenancy is off here, as in CallerTenantOffIntegrationTest.
@TestPropertySource(properties = {
    "elioo.security.mode=trust-gateway",
    "elioo.tenancy.enabled=false",
    "management.endpoint.health.group.readiness.include=readinessState"
})
@DisabledIf(value = "com.elioo.appointment.integration.TestTenancy#servesTenants",
        disabledReason = "With tenancy, start-up refuses trust-gateway mode (TenancyStartupCheck, P51)")
class TrustGatewayModeIntegrationTest extends AbstractIntegrationTest {

    @Test
    @DisplayName("the identity header becomes the caller")
    void headerIsTheCaller() {
        restTestClient.get().uri(WhoAmIRoute.PATH)
                .header("x-identity", "user-a")
                .header("x-roles", "KIT-A")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.userId").isEqualTo("user-a");
    }

    @Test
    @DisplayName("no header is 401")
    void noHeaderIs401() {
        restTestClient.get().uri(WhoAmIRoute.PATH)
                .exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("the roles header carries the caller's roles; another role's route is 403 (accepted: P20)")
    void rolesHeaderIsChecked() {
        restTestClient.get().uri(WhoAmIRoute.DOCTOR_PATH)
                .header("x-identity", "user-a")
                .header("x-roles", "KIT-A")
                .exchange()
                .expectStatus().isForbidden();
        restTestClient.get().uri(WhoAmIRoute.DOCTOR_PATH)
                .header("x-identity", "user-a")
                .header("x-roles", "KIT-A, KIT-B")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.roles.length()").isEqualTo(2);
    }

    @Test
    @DisplayName("a lower-case role in the roles header matches (decided: D4)")
    void lowerCaseRolesHeaderMatches() {
        restTestClient.get().uri(WhoAmIRoute.PATH)
                .header("x-identity", "user-a")
                .header("x-roles", "kit-a")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.roles[0]").isEqualTo("KIT-A");
    }
}

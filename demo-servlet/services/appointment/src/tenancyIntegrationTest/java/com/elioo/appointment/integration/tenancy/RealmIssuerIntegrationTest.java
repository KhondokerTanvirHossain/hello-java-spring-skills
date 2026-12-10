package com.elioo.appointment.integration.tenancy;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import com.elioo.appointment.core.tenancy.TenantDirectory;
import com.elioo.appointment.integration.AbstractIntegrationTest;
import com.elioo.appointment.integration.security.TestJwts;

/**
 * Realm-mode issuers come from the tenant directory (P51, R3): a token is verified only if its issuer is the shared
 * issuer or the realm of a tenant the directory holds, and a realm the directory does not hold yet is answered
 * {@code TENANT_NOT_READY} before any key is fetched. The test issuer decoders check the signature and that the
 * {@code iss} is the issuer the token was resolved for. The reactive stack's test of the same name asks the same
 * questions and expects the same answers.
 */
@DisplayName("Realm issuers")
@Import(TenantProbeRoute.class)
@TestPropertySource(properties = {
    "elioo.test.context=realm-issuer",
    "elioo.tenancy.issuer-base=http://test-issuer/realms/",
    "spring.security.oauth2.resourceserver.jwt.issuer-uri=http://test-issuer"
})
class RealmIssuerIntegrationTest extends AbstractIntegrationTest {

    private static final String TENANT_PATH = TenantProbeRoute.TENANT_PATH;

    @Autowired
    private TenantDirectory directory;

    private void realmTenant(String id, String status, String realm, String updatedAt) {
        directory.apply(id, """
                {"id": "%s", "status": "%s", "modes": ["realm"],
                 "identity": {"realm": "%s", "organizationId": null, "clientIds": []},
                 "hosts": [], "placements": {"appointment": {"database": "shared-1", "schema": "t_%s"}},
                 "offboarding": {"exportRequired": false, "graceDays": 0, "dataRetentionDays": 0, "auditRetention": "with-data"},
                 "plan": "standard", "limits": {"requestsPerSecond": 10}, "updatedAt": "%s"}
                """.formatted(id, status, realm, id, updatedAt));
    }

    @BeforeEach
    void removedRealm() {
        realmTenant("gone", "removed", "t-gone", "2026-12-08T09:00:00Z");
    }

    private void expectRefused(String token, int status, String code) {
        restTestClient.get().uri(TENANT_PATH)
                .headers(headers -> headers.setBearerAuth(token))
                .exchange()
                .expectStatus().isEqualTo(status)
                .expectBody()
                .jsonPath("$.success").isEqualTo(false)
                .jsonPath("$.error.code").isEqualTo(code);
    }

    @Test
    @DisplayName("a token from a realm the directory holds is accepted")
    void knownRealmTokenIsAccepted() {
        restTestClient.get().uri(TENANT_PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.tenantToken("user-a", "alpha", "realm", "KIT-A")))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.tenant").isEqualTo("alpha");
    }

    @Test
    @DisplayName("a token from a realm under the base that the directory does not hold yet is 503 TENANT_NOT_READY with Retry-After: 5")
    void unknownRealmIsNotReady() {
        expectRefused(TestJwts.tenantToken("user-a", "zeta", "realm", "KIT-A"), 503, "TENANT_NOT_READY");
        restTestClient.get().uri(TENANT_PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.tenantToken("user-a", "zeta", "realm", "KIT-A")))
                .exchange()
                .expectHeader().valueEquals("Retry-After", "5");
    }

    @Test
    @DisplayName("an unknown realm is not ready whatever tenant the token claims")
    void unknownRealmIsNotReadyWhateverItClaims() {
        expectRefused(TestJwts.realmToken("user-a", "t-zeta", "alpha", "KIT-A"), 503, "TENANT_NOT_READY");
    }

    @Test
    @DisplayName("a token from a removed tenant's realm is 401 AUTH_REQUIRED")
    void removedRealmIs401() {
        expectRefused(TestJwts.tenantToken("user-a", "gone", "realm", "KIT-A"), 401, "AUTH_REQUIRED");
        expectRefused(TestJwts.realmToken("user-a", "t-gone", "alpha", "KIT-A"), 401, "AUTH_REQUIRED");
    }

    @Test
    @DisplayName("a token whose issuer is outside the base, or names no realm under it, is 401 AUTH_REQUIRED")
    void issuerOutsideBaseIs401() {
        expectRefused(TestJwts.fromIssuer("user-a", "http://elsewhere/realms/t-alpha"), 401, "AUTH_REQUIRED");
        expectRefused(TestJwts.fromIssuer("user-a", "http://test-issuer/realms/"), 401, "AUTH_REQUIRED");
        expectRefused(TestJwts.fromIssuer("user-a", "http://test-issuer/realms/t-alpha/extra"), 401, "AUTH_REQUIRED");
        expectRefused(TestJwts.fromIssuer("user-a", "http://test-issuer/other"), 401, "AUTH_REQUIRED");
    }

    @Test
    @DisplayName("a token from one tenant's realm that claims another tenant is 401 AUTH_REQUIRED")
    void realmTokenClaimingOtherTenantIs401() {
        expectRefused(TestJwts.realmToken("user-a", "t-alpha", "beta", "KIT-A"), 401, "AUTH_REQUIRED");
    }

    @Test
    @DisplayName("a token from the shared realm, in organization mode, is still accepted")
    void sharedRealmTokenStillAccepted() {
        restTestClient.get().uri(TENANT_PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.tenantToken("user-a", "alpha", "organization", "KIT-A")))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.tenant").isEqualTo("alpha");
    }

    @Test
    @DisplayName("a realm that arrives in the directory is accepted from the next request")
    void realmAddedLaterIsAcceptedAfterItArrives() {
        String token = TestJwts.tenantToken("user-a", "epsilon", "realm", "KIT-A");
        expectRefused(token, 503, "TENANT_NOT_READY");

        realmTenant("epsilon", "active", "t-epsilon", "2026-12-08T10:00:00Z");

        restTestClient.get().uri(TENANT_PATH)
                .headers(headers -> headers.setBearerAuth(token))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.tenant").isEqualTo("epsilon");
    }
}

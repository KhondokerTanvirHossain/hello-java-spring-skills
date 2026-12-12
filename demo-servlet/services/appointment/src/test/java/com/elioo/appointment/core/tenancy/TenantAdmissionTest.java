package com.elioo.appointment.core.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.validation.ErrorCode;

/**
 * What a service decides about a caller's tenant (P51, R3, R5): one test per outcome, in the order the checks run.
 * The directory holds one tenant per case; the service's context is {@code meds}.
 */
@DisplayName("TenantAdmission")
class TenantAdmissionTest {

    private static final String ISSUER = "http://test-issuer";
    private static final String ALPHA_REALM_ISSUER = ISSUER + "/realms/t-alpha";

    private final TenantDirectory directory = caughtUp(new TenantDirectory());
    private final TenantAdmission admission = new TenantAdmission(directory,
            new TenancyProperties(true, "meds", null, null, null, null, null, null, null, null, null), ISSUER);
    /** Realm issuers under {@code elioo.tenancy.issuer-base} beside the shared issuer, as a Keycloak-backed service runs. */
    private final TenantAdmission underIssuerBase = new TenantAdmission(directory,
            new TenancyProperties(true, "meds", null, null, null, null, ISSUER + "/realms/", null, null, null, null), ISSUER);

    private static TenantDirectory caughtUp(TenantDirectory directory) {
        directory.markCaughtUp();
        return directory;
    }

    private void tenant(String id, String status, String modes, String realm, String placementContext) {
        tenant(directory, id, status, modes, realm, placementContext);
    }

    private static void tenant(TenantDirectory directory, String id, String status, String modes, String realm,
            String placementContext) {
        directory.apply(id, """
                {"id": "%s", "status": "%s", "modes": [%s],
                 "identity": {"realm": %s, "organizationId": null, "clientIds": []},
                 "hosts": [], "placements": {"%s": {"database": "shared-1", "schema": "t_%s"}},
                 "offboarding": {"exportRequired": false, "graceDays": 0, "dataRetentionDays": 0, "auditRetention": "with-data"},
                 "plan": "standard", "limits": {"requestsPerSecond": 10}, "updatedAt": "2026-12-08T09:00:00Z"}
                """.formatted(id, status, modes, realm == null ? "null" : "\"" + realm + "\"", placementContext, id));
    }

    private static Caller caller(String tenantId) {
        return new Caller("user-a", Set.of("DOCTOR"), tenantId);
    }

    @Test
    @DisplayName("a caller with no tenant is 401 AUTH_REQUIRED")
    void noTenantIs401() {
        assertThat(admission.check(caller(null), null, ISSUER, false)).contains(ErrorCode.AUTH_REQUIRED);
        assertThat(admission.check(null, null, null, false)).contains(ErrorCode.AUTH_REQUIRED);
    }

    @Test
    @DisplayName("a tenant the directory does not hold is 503 TENANT_NOT_READY (R3)")
    void unknownTenantIsNotReady() {
        assertThat(admission.check(caller("ghost"), "organization", ISSUER, false)).contains(ErrorCode.TENANT_NOT_READY);
    }

    @Test
    @DisplayName("before the directory has caught up, a tenant it holds as active is 503 TENANT_NOT_READY, and admitted once it has")
    void beforeCatchUpEveryTenantIsNotReady() {
        TenantDirectory reading = new TenantDirectory();
        TenantAdmission whileReading = new TenantAdmission(reading,
                new TenancyProperties(true, "meds", null, null, null, null, null, null, null, null, null), ISSUER);
        tenant(reading, "alpha", "active", "\"organization\"", null, "meds");

        assertThat(whileReading.check(caller("alpha"), "organization", ISSUER, false))
                .contains(ErrorCode.TENANT_NOT_READY);
        assertThat(whileReading.check(caller("alpha"), "organization", ISSUER, true)).as("a service token, still")
                .contains(ErrorCode.AUTH_REQUIRED);

        reading.markCaughtUp();
        assertThat(whileReading.check(caller("alpha"), "organization", ISSUER, false)).isEmpty();
    }

    @Test
    @DisplayName("a removed tenant is 401 AUTH_REQUIRED")
    void removedIs401() {
        tenant("old", "removed", "\"organization\"", null, "meds");

        assertThat(admission.check(caller("old"), "organization", ISSUER, false)).contains(ErrorCode.AUTH_REQUIRED);
    }

    @Test
    @DisplayName("a suspended tenant is 403 TENANT_SUSPENDED")
    void suspendedIs403Suspended() {
        tenant("gamma", "suspended", "\"organization\"", null, "meds");

        assertThat(admission.check(caller("gamma"), "organization", ISSUER, false)).contains(ErrorCode.TENANT_SUSPENDED);
    }

    @Test
    @DisplayName("an offboarding tenant is 403 TENANT_SUSPENDED")
    void offboardingIs403Suspended() {
        tenant("leaving", "offboarding", "\"organization\"", null, "meds");

        assertThat(admission.check(caller("leaving"), "organization", ISSUER, false)).contains(ErrorCode.TENANT_SUSPENDED);
    }

    @Test
    @DisplayName("a provisioning tenant is 503 TENANT_NOT_READY")
    void provisioningIsNotReady() {
        tenant("omega", "provisioning", "\"organization\"", null, "meds");

        assertThat(admission.check(caller("omega"), "organization", ISSUER, false)).contains(ErrorCode.TENANT_NOT_READY);
    }

    @Test
    @DisplayName("a mode the tenant does not use, or a token with no valid mode, is 403 TENANT_MODE_MISMATCH")
    void modeMismatchIs403() {
        tenant("north", "active", "\"organization\"", null, "meds");

        assertThat(admission.check(caller("north"), "api-client", ISSUER, false)).contains(ErrorCode.TENANT_MODE_MISMATCH);
        assertThat(admission.check(caller("north"), "realm", ALPHA_REALM_ISSUER, false)).contains(ErrorCode.TENANT_MODE_MISMATCH);
        assertThat(admission.check(caller("north"), null, ISSUER, false)).contains(ErrorCode.TENANT_MODE_MISMATCH);
        assertThat(admission.check(caller("north"), "nonsense", ISSUER, false)).contains(ErrorCode.TENANT_MODE_MISMATCH);
    }

    @Test
    @DisplayName("a realm token whose issuer is another tenant's realm, or no realm, is 401 AUTH_REQUIRED")
    void realmIssuerMismatchIs401() {
        tenant("alpha", "active", "\"realm\"", "t-alpha", "meds");

        assertThat(admission.check(caller("alpha"), "realm", ISSUER + "/realms/t-beta", false)).contains(ErrorCode.AUTH_REQUIRED);
        assertThat(admission.check(caller("alpha"), "realm", ISSUER, false)).contains(ErrorCode.AUTH_REQUIRED);
        assertThat(admission.check(caller("alpha"), "realm", null, false)).contains(ErrorCode.AUTH_REQUIRED);
    }

    @Test
    @DisplayName("a token from one tenant's realm that claims another tenant in organization or api-client mode is 401 AUTH_REQUIRED")
    void realmIssuerTokenClaimingOrganizationModeForOtherTenantIs401() {
        tenant("alpha", "active", "\"realm\"", "t-alpha", "meds");
        tenant("beta", "active", "\"realm\", \"organization\", \"api-client\"", "t-beta", "meds");
        tenant("delta", "active", "\"organization\", \"api-client\"", null, "meds");

        assertThat(underIssuerBase.check(caller("beta"), "organization", ALPHA_REALM_ISSUER, false)).contains(ErrorCode.AUTH_REQUIRED);
        assertThat(underIssuerBase.check(caller("beta"), "api-client", ALPHA_REALM_ISSUER, false)).contains(ErrorCode.AUTH_REQUIRED);
        assertThat(underIssuerBase.check(caller("delta"), "organization", ALPHA_REALM_ISSUER, false)).contains(ErrorCode.AUTH_REQUIRED);
        assertThat(underIssuerBase.check(caller("beta"), "organization", ISSUER + "/realms/t-beta", false)).isEmpty();
        assertThat(underIssuerBase.check(caller("beta"), "organization", ISSUER, false)).isEmpty();
        assertThat(underIssuerBase.check(caller("alpha"), "realm", ALPHA_REALM_ISSUER, false)).isEmpty();
    }

    @Test
    @DisplayName("a token from the shared issuer in realm mode is 401 AUTH_REQUIRED, even for a tenant whose realm the issuer names")
    void sharedIssuerWithRealmModeIs401() {
        tenant("shared", "active", "\"realm\", \"organization\"", "shared", "meds");
        TenantAdmission sharedRealm = new TenantAdmission(directory,
                new TenancyProperties(true, "meds", null, null, null, null, ISSUER + "/realms/", null, null, null, null),
                ISSUER + "/realms/shared");

        assertThat(sharedRealm.check(caller("shared"), "realm", ISSUER + "/realms/shared", false)).contains(ErrorCode.AUTH_REQUIRED);
        assertThat(admission.check(caller("shared"), "realm", ISSUER, false)).contains(ErrorCode.AUTH_REQUIRED);
        assertThat(sharedRealm.check(caller("shared"), "organization", ISSUER + "/realms/shared", false)).isEmpty();
    }

    @Test
    @DisplayName("an active tenant with no placement for this service's context is 503 TENANT_NOT_READY")
    void missingPlacementIsNotReady() {
        tenant("alpha", "active", "\"organization\"", null, "other-service");

        assertThat(admission.check(caller("alpha"), "organization", ISSUER, false)).contains(ErrorCode.TENANT_NOT_READY);
    }

    @Test
    @DisplayName("isolation=rls: no placement is needed, and every other refusal still applies (R20)")
    void rlsAdmitsTenantWithoutPlacement() {
        TenantAdmission rls = new TenantAdmission(directory,
                new TenancyProperties(true, "meds", null, null, null, null, null, null, null, null, TenancyProperties.RLS), ISSUER);
        tenant("alpha", "active", "\"organization\"", null, "other-service");
        tenant("gamma", "suspended", "\"organization\"", null, "other-service");

        assertThat(rls.check(caller("alpha"), "organization", ISSUER, false)).isEmpty();
        assertThat(rls.check(caller("ghost"), "organization", ISSUER, false)).contains(ErrorCode.TENANT_NOT_READY);
        assertThat(rls.check(caller("gamma"), "organization", ISSUER, false)).contains(ErrorCode.TENANT_SUSPENDED);
        assertThat(rls.check(caller("alpha"), "realm", ISSUER, false)).contains(ErrorCode.TENANT_MODE_MISMATCH);
        assertThat(rls.check(caller("alpha"), "organization", ISSUER, true)).contains(ErrorCode.AUTH_REQUIRED);
    }

    @Test
    @DisplayName("a service token (P42) is 401 on a tenant route, even when it names an admitted tenant (R5)")
    void serviceTokenOnTenantRouteIs401() {
        tenant("alpha", "active", "\"organization\"", null, "meds");

        assertThat(admission.check(caller("alpha"), "organization", ISSUER, true)).contains(ErrorCode.AUTH_REQUIRED);
    }

    @Test
    @DisplayName("an active tenant in a mode it uses, with a placement, is admitted: realm needs its own realm's issuer")
    void activeTenantIsAdmitted() {
        tenant("alpha", "active", "\"realm\", \"organization\", \"api-client\"", "t-alpha", "meds");

        assertThat(admission.check(caller("alpha"), "organization", ISSUER, false)).isEmpty();
        assertThat(admission.check(caller("alpha"), "api-client", ISSUER, false)).isEmpty();
        assertThat(admission.check(caller("alpha"), "realm", ALPHA_REALM_ISSUER, false)).isEmpty();
    }

    @Test
    @DisplayName("a realm-mode tenant with no realm of its own admits no token, whatever its issuer names")
    void realmModeWithoutRealmIs401() {
        tenant("norealm", "active", "\"realm\"", null, "meds");

        assertThat(admission.check(caller("norealm"), "realm", ISSUER, false)).contains(ErrorCode.AUTH_REQUIRED);
        assertThat(admission.check(caller("norealm"), "realm", ALPHA_REALM_ISSUER, false)).contains(ErrorCode.AUTH_REQUIRED);
        assertThat(admission.check(caller("norealm"), "realm", null, false)).contains(ErrorCode.AUTH_REQUIRED);
    }

    @Test
    @DisplayName("realmOf reads the segment after /realms/, and nothing else")
    void realmOfReadsTheRealmSegment() {
        assertThat(TenantAdmission.realmOf(ALPHA_REALM_ISSUER)).isEqualTo(Optional.of("t-alpha"));
        assertThat(TenantAdmission.realmOf(ALPHA_REALM_ISSUER + "/")).isEqualTo(Optional.of("t-alpha"));
        assertThat(TenantAdmission.realmOf(ISSUER)).isEmpty();
        assertThat(TenantAdmission.realmOf(ISSUER + "/realms/")).isEmpty();
        assertThat(TenantAdmission.realmOf(null)).isEmpty();
    }
}

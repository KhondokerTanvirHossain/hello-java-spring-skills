package com.elioo.appointment.core.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Which issuers a service trusts, and which one it only has not heard of yet (P51, R3). The directory holds one tenant
 * per case; the shared issuer is {@code https://id.example.org/shared} and the realm base {@code https://id.example.org/realms/}.
 */
@DisplayName("TenantIssuers")
class TenantIssuersTest {

    private static final String SHARED = "https://id.example.org/shared";
    private static final String BASE = "https://id.example.org/realms/";

    private final TenantDirectory directory = new TenantDirectory();
    private final TenantIssuers issuers = new TenantIssuers(directory,
            new TenancyProperties(true, "meds", null, null, null, null, BASE, null, null, null, null), SHARED);

    private void tenant(String id, String status, String modes, String realm) {
        directory.apply(id, """
                {"id": "%s", "status": "%s", "modes": [%s],
                 "identity": {"realm": %s, "organizationId": null, "clientIds": []},
                 "hosts": [], "placements": {"meds": {"database": "shared-1", "schema": "t_%s"}},
                 "offboarding": {"exportRequired": false, "graceDays": 0, "dataRetentionDays": 0, "auditRetention": "with-data"},
                 "plan": "standard", "limits": {"requestsPerSecond": 10}, "updatedAt": "2026-12-08T09:00:00Z"}
                """.formatted(id, status, modes, realm == null ? "null" : "\"" + realm + "\"", id));
    }

    @Test
    @DisplayName("the shared issuer is trusted, and only exactly")
    void sharedIssuerIsTrusted() {
        assertThat(issuers.trusted(SHARED)).isTrue();
        assertThat(issuers.trusted(SHARED + "/")).isFalse();
        assertThat(issuers.trusted(null)).isFalse();
        assertThat(issuers.pending(SHARED)).isFalse();
    }

    @Test
    @DisplayName("a realm in the directory is trusted in every status but removed")
    void directoryRealmsAreTrusted() {
        tenant("alpha", "active", "\"realm\"", "t-alpha");
        tenant("gamma", "suspended", "\"realm\"", "t-gamma");
        tenant("omega", "provisioning", "\"realm\"", "t-omega");
        tenant("leaving", "offboarding", "\"realm\"", "t-leaving");
        tenant("gone", "removed", "\"realm\"", "t-gone");

        assertThat(issuers.trusted(BASE + "t-alpha")).isTrue();
        assertThat(issuers.trusted(BASE + "t-gamma")).isTrue();
        assertThat(issuers.trusted(BASE + "t-omega")).isTrue();
        assertThat(issuers.trusted(BASE + "t-leaving")).isTrue();
        assertThat(issuers.trusted(BASE + "t-gone")).isFalse();
    }

    @Test
    @DisplayName("the realm is the record's identity.realm, never derived from the tenant id")
    void realmIsTheRecordsOwn() {
        tenant("alpha", "active", "\"realm\"", "t-renamed");

        assertThat(issuers.trusted(BASE + "t-renamed")).isTrue();
        assertThat(issuers.trusted(BASE + "t-alpha")).isFalse();
    }

    @Test
    @DisplayName("a realm of a tenant that does not use realm mode is not trusted")
    void realmOfAnotherModeIsNotTrusted() {
        tenant("north", "active", "\"organization\"", "t-north");

        assertThat(issuers.trusted(BASE + "t-north")).isFalse();
        assertThat(issuers.pending(BASE + "t-north")).as("a record names it").isFalse();
    }

    @Test
    @DisplayName("an issuer under the base whose realm no record names is pending, not trusted")
    void unnamedRealmIsPending() {
        tenant("alpha", "active", "\"realm\"", "t-alpha");

        assertThat(issuers.pending(BASE + "t-zeta")).isTrue();
        assertThat(issuers.trusted(BASE + "t-zeta")).isFalse();
        assertThat(issuers.pending(BASE + "t-alpha")).isFalse();
    }

    @Test
    @DisplayName("a removed realm is neither trusted nor pending")
    void removedRealmIsNeither() {
        tenant("gone", "removed", "\"realm\"", "t-gone");

        assertThat(issuers.trusted(BASE + "t-gone")).isFalse();
        assertThat(issuers.pending(BASE + "t-gone")).isFalse();
    }

    @Test
    @DisplayName("an issuer outside the base, or with no single realm segment under it, is neither trusted nor pending")
    void outsideTheBaseIsNeither() {
        for (String issuer : new String[] {"https://elsewhere.example.org/realms/t-alpha", "https://id.example.org/realms",
                BASE, BASE + "t-alpha/", BASE + "t-alpha/extra", BASE + "../shared", "", "t-alpha"}) {
            assertThat(issuers.trusted(issuer)).as("trusted %s", issuer).isFalse();
            assertThat(issuers.pending(issuer)).as("pending %s", issuer).isFalse();
        }
        assertThat(issuers.pending(null)).isFalse();
    }

    @Test
    @DisplayName("with no issuer base no realm issuer is trusted or pending; with no shared issuer none is trusted")
    void noBaseNoRealms() {
        tenant("alpha", "active", "\"realm\"", "t-alpha");
        TenantIssuers none = new TenantIssuers(directory, new TenancyProperties(true, "meds", null, null, null, null, null, null, null, null, null), null);

        assertThat(none.trusted(BASE + "t-alpha")).isFalse();
        assertThat(none.pending(BASE + "t-alpha")).isFalse();
        assertThat(none.trusted(null)).isFalse();
        assertThat(none.trusted("")).isFalse();
    }

    @Test
    @DisplayName("a shared issuer that lives under the base is trusted and never pending")
    void sharedIssuerUnderTheBaseIsNotPending() {
        TenantIssuers underBase = new TenantIssuers(directory,
                new TenancyProperties(true, "meds", null, null, null, null, BASE, null, null, null, null), BASE + "shared");

        assertThat(underBase.trusted(BASE + "shared")).isTrue();
        assertThat(underBase.pending(BASE + "shared")).isFalse();
        assertThat(underBase.pending(BASE + "t-zeta")).isTrue();
    }

    @Test
    @DisplayName("a realm that arrives later is trusted from then on")
    void laterRealmIsTrusted() {
        assertThat(issuers.pending(BASE + "t-epsilon")).isTrue();

        tenant("epsilon", "active", "\"realm\"", "t-epsilon");

        assertThat(issuers.trusted(BASE + "t-epsilon")).isTrue();
        assertThat(issuers.pending(BASE + "t-epsilon")).isFalse();
    }
}

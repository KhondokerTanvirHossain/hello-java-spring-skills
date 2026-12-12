package com.elioo.appointment.core.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;

/**
 * Which issuers a service trusts, and which one it only has not heard of yet (P51, R3). The directory holds one tenant
 * per case; the shared issuer is {@code https://id.example.org/shared} and the realm base {@code https://id.example.org/realms/}.
 */
@DisplayName("TenantIssuers")
class TenantIssuersTest {

    private static final String SHARED = "https://id.example.org/shared";
    private static final String BASE = "https://id.example.org/realms/";

    private final TenantDirectory directory = caughtUp(new TenantDirectory());
    private final TenantIssuers issuers = new TenantIssuers(directory,
            new TenancyProperties(true, "meds", null, null, null, null, BASE, null, null, null, null), SHARED);

    private static TenantDirectory caughtUp(TenantDirectory directory) {
        directory.markCaughtUp();
        return directory;
    }

    private void tenant(String id, String status, String modes, String realm) {
        tenant(directory, id, status, modes, realm);
    }

    private static void tenant(TenantDirectory directory, String id, String status, String modes, String realm) {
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

    @Test
    @DisplayName("before the directory has caught up no realm is trusted and every realm under the base is pending; the shared issuer is trusted")
    void beforeCatchUpEveryRealmIsPending() {
        TenantDirectory reading = new TenantDirectory();
        TenantIssuers whileReading = new TenantIssuers(reading,
                new TenancyProperties(true, "meds", null, null, null, null, BASE, null, null, null, null), SHARED);
        tenant(reading, "alpha", "active", "\"realm\"", "t-alpha");
        tenant(reading, "gone", "removed", "\"realm\"", "t-gone");

        assertThat(whileReading.trusted(SHARED)).isTrue();
        assertThat(whileReading.pending(SHARED)).isFalse();
        assertThat(whileReading.trusted(BASE + "t-alpha")).isFalse();
        assertThat(whileReading.pending(BASE + "t-alpha")).isTrue();
        assertThat(whileReading.pending(BASE + "t-gone")).isTrue();
        assertThat(whileReading.pending("https://elsewhere.example.org/realms/t-alpha")).as("outside the base").isFalse();

        reading.markCaughtUp();
        assertThat(whileReading.trusted(BASE + "t-alpha")).isTrue();
        assertThat(whileReading.pending(BASE + "t-alpha")).isFalse();
        assertThat(whileReading.pending(BASE + "t-gone")).isFalse();
    }

    /** The settings with the issuer base and, when not null, the internal one. */
    private static TenancyProperties withInternalBase(String internalBase) {
        return new TenancyProperties(true, "meds", null, null, null, null, BASE, internalBase, null, null, null);
    }

    @Test
    @DisplayName("a decoder's key set: the shared issuer's jwk-set-uri first, then the internal base for a realm, else "
            + "none (found from the issuer)")
    void keySetSourceOrder() {
        String internal = "http://keycloak:8080/realms/";
        String sharedKeys = "http://keycloak:8080/realms/shared/protocol/openid-connect/certs";
        String underBase = BASE + "shared";
        String realmKeys = internal + "t-alpha/protocol/openid-connect/certs";

        assertThat(TenantIssuers.keySetUri(withInternalBase(internal), SHARED, sharedKeys, SHARED))
                .as("the shared issuer with a jwk-set-uri").contains(sharedKeys);
        assertThat(TenantIssuers.keySetUri(withInternalBase(internal), underBase, sharedKeys, underBase))
                .as("jwk-set-uri first, even for a shared issuer under the base").contains(sharedKeys);
        assertThat(TenantIssuers.keySetUri(withInternalBase(internal), SHARED, sharedKeys, BASE + "t-alpha"))
                .as("a realm with the internal base").contains(realmKeys);
        assertThat(TenantIssuers.keySetUri(withInternalBase("http://keycloak:8080/realms"), SHARED, null,
                BASE + "t-alpha")).as("the internal base without its last slash").contains(realmKeys);

        assertThat(TenantIssuers.keySetUri(withInternalBase(internal), SHARED, " ", SHARED))
                .as("the shared issuer with a blank jwk-set-uri").isEmpty();
        assertThat(TenantIssuers.keySetUri(withInternalBase(null), SHARED, sharedKeys, BASE + "t-alpha"))
                .as("a realm with no internal base").isEmpty();
        assertThat(TenantIssuers.keySetUri(withInternalBase(""), SHARED, sharedKeys, BASE + "t-alpha"))
                .as("a realm with an empty internal base (tenancy.properties' default)").isEmpty();
        assertThat(TenantIssuers.keySetUri(withInternalBase(internal), SHARED, sharedKeys,
                "https://elsewhere.example.org/realms/t-alpha")).as("an issuer outside the base").isEmpty();
    }

    /** A bean present exactly when the realm issuers' beans are. */
    @Configuration(proxyBeanMethods = false)
    static class OnIssuerBase {

        @Bean
        @Conditional(TenantIssuers.IssuerBaseSet.class)
        String realmIssuers() {
            return "realm issuers";
        }
    }

    @Test
    @DisplayName("the realm issuers' beans exist when issuer-base is set, not blank; a quote in it is no failed start")
    void issuerBaseSetIsReadAsAValue() {
        for (String base : new String[] {BASE, "https://id.example.org/it's/realms/"}) {
            withIssuerBase(base).run(context -> assertThat(context).hasNotFailed().hasBean("realmIssuers"));
        }
        for (String base : new String[] {"", " "}) {
            withIssuerBase(base).run(context -> assertThat(context).hasNotFailed().doesNotHaveBean("realmIssuers"));
        }
        new ApplicationContextRunner().withUserConfiguration(OnIssuerBase.class)
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean("realmIssuers"));
    }

    private static ApplicationContextRunner withIssuerBase(String base) {
        return new ApplicationContextRunner().withUserConfiguration(OnIssuerBase.class)
                .withInitializer(context -> context.getEnvironment().getPropertySources()
                        .addFirst(new MapPropertySource("run", Map.of("elioo.tenancy.issuer-base", base))));
    }
}

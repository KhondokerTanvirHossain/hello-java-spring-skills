package com.elioo.tenants.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.tenants.config.RegistryProperties.Audit;
import com.elioo.tenants.config.RegistryProperties.Context;
import com.elioo.tenants.config.RegistryProperties.Database;
import com.elioo.tenants.config.RegistryProperties.Flags;
import com.elioo.tenants.config.RegistryProperties.Keycloak;

@DisplayName("RegistryProperties")
class RegistryPropertiesTest {

    private static final Map<String, Database> DATABASES = Map.of("main", new Database("jdbc:postgresql://db/main", "tenant_provisioner", "pw-db"));

    private static Keycloak keycloak() {
        return new Keycloak("http://keycloak:8080", "master", "admin", "pw-kc-admin", "shared", "t-", "tenants.internal",
                "/work/overlay.env", "/opt/overlay", "/opt/keycloak/bin/kcadm.sh", "secret-gateway", "secret-audit-console",
                "admin", List.of("doctor"), "https://{host}");
    }

    private static RegistryProperties with(Map<String, Context> contexts) {
        return new RegistryProperties(DATABASES, contexts, "example.test", keycloak(),
                new Flags("http://flags:8080", "token-flags", Map.of("appointment-booking", true)), new Audit(true),
                50, Duration.ofMinutes(15), Duration.ofHours(6), Duration.ofSeconds(5));
    }

    @Test
    @DisplayName("a context name that would make a tenant role name longer than 63 bytes is refused")
    void contextNameTooLongForARoleRefused() {
        // t_ + a 31-character slug + __ + context + _rw must fit 63 bytes: 25 characters of context at most.
        assertThat(with(Map.of("a".repeat(25), new Context("main", List.of("appointment")))).contexts()).hasSize(1);
        assertThatThrownBy(() -> with(Map.of("a".repeat(26), new Context("main", List.of("appointment")))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("a".repeat(26));
        for (String bad : new String[] {"Clinic", "1clinic", "cl-inic", "", "cli nic"}) {
            assertThatThrownBy(() -> with(Map.of(bad, new Context("main", List.of("appointment")))))
                    .as(bad).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    @DisplayName("a context whose default database is not a configured alias is refused")
    void contextWithUnknownDatabaseRefused() {
        assertThatThrownBy(() -> with(Map.of("clinic", new Context("elsewhere", List.of("appointment")))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("elsewhere");
    }

    @Test
    @DisplayName("a context with no services, or a service name that is not a service name, is refused")
    void contextWithoutServicesRefused() {
        assertThatThrownBy(() -> with(Map.of("clinic", new Context("main", List.of()))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("clinic");
        for (String bad : new String[] {"Appointment", "-x", "a_b", ""}) {
            assertThatThrownBy(() -> with(Map.of("clinic", new Context("main", List.of(bad)))))
                    .as(bad).isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static Keycloak keycloak(String adminRealm, String sharedRealm, String realmPrefix) {
        return new Keycloak("http://keycloak:8080", adminRealm, "admin", "pw-kc-admin", sharedRealm, realmPrefix, "tenants.internal",
                "/work/overlay.env", "/opt/overlay", "/opt/keycloak/bin/kcadm.sh", "secret-gateway", "secret-audit-console",
                "admin", List.of("doctor"), "https://{host}");
    }

    private static RegistryProperties with(Map<String, Database> databases, Map<String, Context> contexts, Keycloak keycloak) {
        return new RegistryProperties(databases, contexts, "example.test", keycloak,
                new Flags("http://flags:8080", "token-flags", Map.of()), new Audit(true),
                50, Duration.ofMinutes(15), Duration.ofHours(6), Duration.ofSeconds(5));
    }

    @Test
    @DisplayName("a service name of 59 characters is allowed, of 60 refused: app_<service> must fit 63 bytes")
    void serviceNameOver59CharactersRefused() {
        assertThat(with(Map.of("clinic", new Context("main", List.of("a".repeat(59))))).contexts()).hasSize(1);
        assertThatThrownBy(() -> with(Map.of("clinic", new Context("main", List.of("a".repeat(60))))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("a".repeat(60));
        assertThat(RegistryProperties.validServiceName("a".repeat(59))).isTrue();
        assertThat(RegistryProperties.validServiceName("a".repeat(60))).isFalse();
        assertThat(("app_" + "a".repeat(59)).getBytes(java.nio.charset.StandardCharsets.UTF_8)).hasSize(63);
    }

    @Test
    @DisplayName("a service named platform or tenant is refused, as the kit refuses it; a name that only starts so is not")
    void reservedServiceNamesRefused() {
        for (String reserved : new String[] {"platform", "tenant"}) {
            assertThatThrownBy(() -> with(Map.of("clinic", new Context("main", List.of("appointment", reserved)))))
                    .as(reserved).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("spring.application.name must not be platform or tenant"
                            + " (the platform's topics and the tenant flag overrides)");
            assertThat(RegistryProperties.validServiceName(reserved)).as(reserved).isFalse();
        }
        for (String service : new String[] {"platforms", "tenant-registry", "platform-x", "health-record"}) {
            assertThat(with(Map.of("clinic", new Context("main", List.of(service)))).contexts()).as(service).hasSize(1);
            assertThat(RegistryProperties.validServiceName(service)).as(service).isTrue();
        }
    }

    @Test
    @DisplayName("a database alias the tenant event's schema refuses is refused at start")
    void databaseAliasMustMatchTheEventSchema() {
        Map<String, Context> contexts = Map.of("clinic", new Context("main", List.of("appointment")));
        Database db = new Database("jdbc:postgresql://db/x", "tenant_provisioner", "pw");
        assertThat(with(Map.of("main", db, "a" + "b".repeat(30), db), contexts, keycloak()).databases()).hasSize(2);
        for (String bad : new String[] {"Main", "1main", "main_2", "a" + "b".repeat(31), "-main", ""}) {
            assertThatThrownBy(() -> with(Map.of("main", db, bad, db), contexts, keycloak()))
                    .as(bad).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Database alias");
        }
    }

    @Test
    @DisplayName("two contexts with one default database are refused: one database holds at most one context of a tenant")
    void twoContextsInOneDefaultDatabaseRefused() {
        Database db = new Database("jdbc:postgresql://db/x", "tenant_provisioner", "pw");
        assertThatThrownBy(() -> with(Map.of("main", db), Map.of("clinic", new Context("main", List.of("appointment")),
                "billing", new Context("main", List.of("invoice"))), keycloak()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("share the default database 'main'");
        assertThat(with(Map.of("main", db, "ledger", db), Map.of("clinic", new Context("main", List.of("appointment")),
                "billing", new Context("ledger", List.of("invoice"))), keycloak()).contexts()).hasSize(2);
    }

    @Test
    @DisplayName("a shared or admin realm that is the realm prefix and a slug is refused: a tenant could be given it")
    void sharedOrAdminRealmThatATenantRealmCouldBeRefused() {
        Map<String, Context> contexts = Map.of("clinic", new Context("main", List.of("appointment")));
        assertThatThrownBy(() -> with(DATABASES, contexts, keycloak("master", "t-shared", "t-")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("t-shared");
        assertThatThrownBy(() -> with(DATABASES, contexts, keycloak("tenant-admin", "shared", "tenant-")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("tenant-admin");
        // The rest is no slug (too short, a double hyphen, a trailing hyphen): no tenant can be named so.
        for (String shared : new String[] {"t-a", "t-a--b", "t-ab-", "t-", "shared"}) {
            assertThat(with(DATABASES, contexts, keycloak("master", shared, "t-")).keycloak().sharedRealm()).isEqualTo(shared);
        }
    }

    @Test
    @DisplayName("toString shows no password, client secret or token of any part")
    void toStringMasksEveryPasswordSecretAndToken() {
        RegistryProperties properties = with(Map.of("clinic", new Context("main", List.of("appointment"))));
        String shown = properties.toString() + properties.databases().get("main") + properties.keycloak() + properties.flags();
        for (String secret : new String[] {"pw-db", "pw-kc-admin", "secret-gateway", "secret-audit-console", "token-flags"}) {
            assertThat(shown).as(secret).doesNotContain(secret);
        }
        assertThat(shown).contains("tenant_provisioner").contains("http://keycloak:8080").contains("http://flags:8080");
    }

    @Test
    @DisplayName("flags are on when a url is given, and off when it is blank or absent")
    void flagsEnabledNeedsAUrl() {
        assertThat(new Flags("http://flags", "t", Map.of()).enabled()).isTrue();
        assertThat(new Flags("", "t", Map.of()).enabled()).isFalse();
        assertThat(new Flags(null, null, Map.of()).enabled()).isFalse();
    }

    private static Keycloak keycloak(String url, String gatewayOrigin) {
        return new Keycloak(url, "master", "admin", "pw-kc-admin", "shared", "t-", "tenants.internal", "/work/overlay.env",
                "/opt/overlay", "/opt/keycloak/bin/kcadm.sh", "secret-gateway", "secret-audit-console", "admin", List.of("doctor"),
                gatewayOrigin);
    }

    private static RegistryProperties with(String baseDomain, Keycloak keycloak) {
        return new RegistryProperties(DATABASES, Map.of("clinic", new Context("main", List.of("appointment"))), baseDomain, keycloak,
                new Flags("http://flags:8080", "token-flags", Map.of()), new Audit(true), 50, Duration.ofMinutes(15),
                Duration.ofHours(6), Duration.ofSeconds(5));
    }

    @Test
    @DisplayName("a base domain that does not make <slug>.<base-domain> a host name is refused; one in capitals is lowered")
    void baseDomainMustMakeAHostName() {
        Keycloak keycloak = keycloak("http://keycloak:8080", "https://{host}");
        assertThat(with("Example.ORG.", keycloak).baseDomain()).isEqualTo("example.org");
        assertThat(with("localhost", keycloak).baseDomain()).isEqualTo("localhost");
        for (String bad : new String[] {"https://example.org", "example.org/x", "exa mple.org", "-example.org", "example..org",
            "a".repeat(64) + ".org", // A host of 245 characters, but no room for a slug in front of it.
            "a." + "b".repeat(60) + "." + "c".repeat(60) + "." + "d".repeat(60) + "." + "e".repeat(60)}) {
            assertThatThrownBy(() -> with(bad, keycloak)).as(bad).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Base domain");
        }
    }

    @Test
    @DisplayName("a gateway origin without {host}, with a path or with a trailing slash is refused")
    void gatewayOriginMustBeAnOriginWithTheHost() {
        for (String good : new String[] {"https://{host}", "http://{host}:8080", "https://{host}.edge.example"}) {
            assertThat(with("example.org", keycloak("http://keycloak:8080", good)).keycloak().gatewayOrigin()).isEqualTo(good);
        }
        for (String bad : new String[] {"https://app.example.org", "https://{host}/", "https://{host}/app", "{host}",
            "ftp://{host}", "https://{host}:port"}) {
            assertThatThrownBy(() -> with("example.org", keycloak("http://keycloak:8080", bad))).as(bad)
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("gateway-origin");
        }
    }

    @Test
    @DisplayName("a trailing slash of the Keycloak URL is dropped, so no path the registry adds has two")
    void keycloakUrlLosesItsTrailingSlash() {
        assertThat(keycloak("http://keycloak:8080/", "https://{host}").url()).isEqualTo("http://keycloak:8080");
        assertThat(keycloak("http://keycloak:8080/auth//", "https://{host}").url()).isEqualTo("http://keycloak:8080/auth");
        assertThat(keycloak("http://keycloak:8080", "https://{host}").url()).isEqualTo("http://keycloak:8080");
    }
}

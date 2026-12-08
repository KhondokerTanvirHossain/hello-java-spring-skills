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
}

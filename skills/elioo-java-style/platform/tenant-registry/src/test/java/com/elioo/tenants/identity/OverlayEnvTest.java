package com.elioo.tenants.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.elioo.tenants.config.RegistryProperties.Keycloak;

@DisplayName("OverlayEnv")
class OverlayEnvTest {

    private static final Keycloak KEYCLOAK = new Keycloak("http://keycloak:8080", "master", "admin", "pw-kc-admin", "shared", "t-",
            "tenants.internal", "/work/overlay.env", "/opt/overlay", "/opt/keycloak/bin/kcadm.sh", "secret-gw-value",
            "secret-audit-value", "admin", List.of("doctor", "patient"), "https://{host}");

    private static final List<String> BASE = List.of(
            "# the system's values",
            "",
            "KC_URL=https://auth.example",
            "KC_REALM=health",
            "KC_ADMIN_REALM=health",
            "SYSTEM_AUDIENCE=health-api",
            "ROLES=patient,doctor,admin",
            "GATEWAY_CLIENT_ID=health-gateway",
            "GATEWAY_BASE_URL=https://app.example",
            "TENANCY=shared-realm",
            "TENANT_ID=somebody",
            "GATEWAY_ORIGINS=https://other.example",
            "REGISTRY_CONSOLE_CLIENT_ID=health-registry",
            "REGISTRY_CONSOLE_BASE_URL=https://registry.example",
            "GATEWAY_CLIENT_SECRET=leaked-by-mistake",
            "ENVIRONMENT=dev");

    private static String render(OverlayRequest request) {
        return OverlayEnv.render(BASE, KEYCLOAK, request);
    }

    @Test
    @DisplayName("a tenant realm gets its realm, slug, origins and the first origin as the gateway base URL")
    void tenantRealm() {
        String env = render(new OverlayRequest("t-acme", "tenant-realm", "acme", true, null, null, null, null,
                List.of("https://acme.example.org", "https://care.example.org")));
        assertThat(env.lines()).contains("KC_URL=http://keycloak:8080", "KC_REALM=t-acme", "KC_ADMIN_REALM=master",
                "TENANCY=tenant-realm", "TENANT_ID=acme", "TENANT_REALM_PREFIX=t-", "GATEWAY_BASE_URL=https://acme.example.org",
                "GATEWAY_ORIGINS=https://acme.example.org,https://care.example.org", "GATEWAY_CLIENT_ID=health-gateway",
                "SYSTEM_AUDIENCE=health-api", "ENVIRONMENT=dev");
        assertThat(env.lines().filter(line -> line.startsWith("KC_REALM=")).count()).isEqualTo(1);
        assertThat(env.lines().filter(line -> line.startsWith("TENANCY=")).count()).isEqualTo(1);
    }

    @Test
    @DisplayName("no secret, no admin password and no registry console reach the file")
    void noSecrets() {
        String env = render(new OverlayRequest("t-acme", "tenant-realm", "acme", true, null, null, null, null,
                List.of("https://acme.example.org")));
        assertThat(env).doesNotContain("pw-kc-admin", "secret-gw-value", "secret-audit-value", "leaked-by-mistake", "REGISTRY_CONSOLE",
                "KC_ADMIN_PASSWORD", "KC_ADMIN_USER");
    }

    @Test
    @DisplayName("an API client gets the roles of the settings, its auth and its JWKS URL")
    void apiClient() {
        String env = render(new OverlayRequest("shared", "shared-realm", "acme", false, "acme", List.of("doctor", "patient"),
                "private-key-jwt", "https://acme.example/jwks.json", List.of()));
        assertThat(env.lines()).contains("TENANCY=shared-realm", "KC_REALM=shared", "API_CLIENT_ROLES=doctor,patient",
                "API_CLIENT_AUTH=private-key-jwt", "API_CLIENT_JWKS_URL=https://acme.example/jwks.json",
                "GATEWAY_BASE_URL=https://app.example");
        assertThat(env.lines().filter(line -> line.startsWith("GATEWAY_ORIGINS="))).isEmpty();
    }

    @Test
    @DisplayName("a shared realm keeps the system's gateway base URL and has no tenant id when none is given")
    void sharedRealm() {
        String env = render(new OverlayRequest("shared", "shared-realm", null, false, null, null, null, null, List.of()));
        assertThat(env.lines().filter(line -> line.startsWith("TENANT_ID="))).isEmpty();
        assertThat(env.lines().filter(line -> line.startsWith("API_CLIENT_"))).isEmpty();
        assertThat(env.lines()).contains("GATEWAY_BASE_URL=https://app.example");
    }

    @Test
    @DisplayName("a system value is read as the overlay reads it: blanks around the key and value, and quotes, dropped")
    void systemValueReadAsTheOverlayReadsIt(@TempDir Path dir) throws IOException {
        Path file = Files.write(dir.resolve("overlay.env"), List.of("# GATEWAY_CLIENT_ID=commented",
                "  GATEWAY_CLIENT_ID = \"health-gateway\"  ", "AUDIT_CONSOLE_CLIENT_ID='health-audit-console'", "MOBILE_CLIENT_ID=",
                "ROLES=patient,doctor"));
        Keycloak settings = new Keycloak("http://keycloak:8080", "master", "admin", "pw-kc-admin", "shared", "t-", "tenants.internal",
                file.toString(), "/opt/overlay", "/opt/keycloak/bin/kcadm.sh", null, null, "admin", List.of("doctor"), "https://{host}");
        OverlayRunner overlay = new OverlayRunner(settings, Duration.ofSeconds(5));
        assertThat(overlay.systemValue("GATEWAY_CLIENT_ID")).isEqualTo("health-gateway");
        assertThat(overlay.systemValue("AUDIT_CONSOLE_CLIENT_ID")).isEqualTo("health-audit-console");
        assertThat(overlay.systemValue("ROLES")).isEqualTo("patient,doctor");
        assertThat(overlay.systemValue("MOBILE_CLIENT_ID")).isNull();
        assertThat(overlay.systemValue("SYSTEM_AUDIENCE")).isNull();
        assertThat(OverlayEnv.value(List.of("GATEWAY_CLIENT_ID=\""), "GATEWAY_CLIENT_ID")).isEqualTo("\"");
    }
}

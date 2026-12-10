package com.elioo.tenants.tenant;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.config.RegistryProperties.Audit;
import com.elioo.tenants.config.RegistryProperties.Context;
import com.elioo.tenants.config.RegistryProperties.Database;
import com.elioo.tenants.config.RegistryProperties.Flags;
import com.elioo.tenants.config.RegistryProperties.Keycloak;

/** The settings and the valid request the tenant tests start from. */
final class TestSettings {

    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-08T10:00:00Z"), ZoneOffset.UTC);

    private TestSettings() {
    }

    /** Two databases and two contexts, each context defaulting to its own database. */
    static RegistryProperties settings() {
        Map<String, Database> databases = Map.of(
                "main", new Database("jdbc:postgresql://db/main", "tenant_provisioner", "pw-main"),
                "ledger", new Database("jdbc:postgresql://db/ledger", "tenant_provisioner", "pw-ledger"));
        Map<String, Context> contexts = Map.of(
                "clinic", new Context("main", List.of("appointment")),
                "billing", new Context("ledger", List.of("invoice")));
        Keycloak keycloak = new Keycloak("http://keycloak:8080", "master", "admin", "pw-kc", "shared", "t-",
                "tenants.internal", "/work/overlay.env", "/opt/overlay", "/opt/keycloak/bin/kcadm.sh", "secret-gw",
                "secret-audit", "admin", List.of("doctor"), "https://{host}");
        return new RegistryProperties(databases, contexts, "example.org", keycloak,
                new Flags("http://flags:8080", "token-flags", Map.of()), new Audit(true), 50,
                Duration.ofMinutes(15), Duration.ofHours(6), Duration.ofSeconds(5));
    }

    /** A request that breaks no rule: a realm tenant with its first admin. */
    static NewTenantRequest valid() {
        return new NewTenantRequest("acme", "Acme Clinics", List.of("realm"), null, null, null, null, null,
                new Tenant.FirstAdmin("admin", "admin@acme.example.org"), null);
    }
}

package com.elioo.tenants.tenant;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.config.RegistryProperties.Audit;
import com.elioo.tenants.config.RegistryProperties.Context;
import com.elioo.tenants.config.RegistryProperties.Database;
import com.elioo.tenants.config.RegistryProperties.Flags;
import com.elioo.tenants.config.RegistryProperties.Keycloak;

/** Tenants for the integration tests: each with a slug of its own, because the database is shared by the run. */
public final class TenantFixtures {

    public static final Clock CLOCK = Clock.systemUTC();

    private TenantFixtures() {
    }

    /** A slug no other test uses. */
    public static String slug() {
        return "t" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    public static RegistryProperties settings() {
        Map<String, Database> databases = Map.of("main", new Database("jdbc:postgresql://db/main", "tenant_provisioner", "pw"));
        Map<String, Context> contexts = Map.of("clinic", new Context("main", List.of("appointment")));
        Keycloak keycloak = new Keycloak("http://keycloak:8080", "master", "admin", "pw", "shared", "t-", "tenants.internal",
                "/work/overlay.env", "/opt/overlay", "/opt/keycloak/bin/kcadm.sh", "s1", "s2", "admin", List.of("doctor"),
                "https://{host}");
        return new RegistryProperties(databases, contexts, "example.org", keycloak,
                new Flags("http://flags:8080", "token", Map.of()), new Audit(true), 50, Duration.ofMinutes(15),
                Duration.ofHours(6), Duration.ofSeconds(5));
    }

    /** A valid request for a realm tenant of this slug, with more hosts when given. */
    public static NewTenantRequest request(String slug, String... hosts) {
        return new NewTenantRequest(slug, "Tenant " + slug, List.of("realm"), List.of(hosts), null, null, null, null,
                new Tenant.FirstAdmin("admin", "admin@" + slug + ".example.org"), null);
    }

    public static Tenant tenant(String slug, String... hosts) {
        return request(slug, hosts).toTenant(settings(), CLOCK);
    }

    public static Instant now() {
        return Instant.now(CLOCK);
    }
}

package com.elioo.appointment.core.tenancy;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.http.server.PathContainer;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/**
 * {@code elioo.tenancy.*} (P51). {@code enabled} is false in the kit and true in {@code tenancy.properties}.
 *
 * @param enabled        whether the service serves tenants
 * @param context        this service's context name in role names {@code t_<slug>__<context>_rw}: at most 25
 *                       characters so the longest role name fits Postgres' 63 (R15)
 * @param tenantRoutes   route patterns whose callers must carry a tenant; default {@code /api/**} (R4)
 * @param platformRoutes route patterns that never bind a tenant; default none (R4)
 * @param directory      where the tenant directory is read from (R2)
 * @param tenantTaggedMetrics the observations (meters) that carry the low-cardinality {@code tenant} tag, by name;
 *                       default {@code http.server.requests}. No other meter carries it.
 * @param issuerBase     where tenant realms issue tokens, ending in {@code /realms/} (for example
 *                       {@code https://id.example.org/realms/}): a realm tenant's issuer is this plus its
 *                       {@code identity.realm}. Required when any tenant uses {@code realm} mode: with it unset the
 *                       service verifies one issuer only and a realm token is refused. Set, the service resolves the
 *                       issuer of each token from the tenant directory.
 * @param internalIssuerBase where the service fetches the realms' keys inside the cluster, ending in {@code /realms/} like
 *                       {@code issuerBase} (for example {@code http://keycloak:8080/realms/}): a realm's keys are read from
 *                       this plus the realm plus {@code /protocol/openid-connect/certs}, while the token's {@code iss} is
 *                       still checked against {@code issuerBase} plus the realm. Unset, a realm's keys are found from its
 *                       issuer. Used only with {@code issuerBase}.
 * @param platformDatabase the alias of the database that holds the {@code platform} tables (isolation {@code schema})
 * @param databases      the databases tenants are placed on, by alias (isolation {@code schema})
 * @param isolation      how tenants' rows are kept apart (R20): {@code schema} (default), a schema per tenant on the
 *                       tenant data path (placements, a pool per database, tenant transactions, the migrator across
 *                       tenant schemas); {@code rls}, identity only: the directory, readiness, admission and the
 *                       caller's tenant stay, the service keeps its one schema and pool and isolates rows itself with
 *                       row-level security, setting {@code app.tenant} in its own transactions
 */
@ConfigurationProperties("elioo.tenancy")
@Validated
public record TenancyProperties(
        boolean enabled,
        @NotNull @Pattern(regexp = "^[a-z][a-z0-9_]{0,24}$") String context,
        @DefaultValue("/api/**") List<String> tenantRoutes,
        @DefaultValue List<String> platformRoutes,
        @DefaultValue @Valid Directory directory,
        @DefaultValue("http.server.requests") List<String> tenantTaggedMetrics,
        String issuerBase,
        String internalIssuerBase,
        String platformDatabase,
        @DefaultValue Map<String, @Valid TenantDatabase> databases,
        @DefaultValue(TenancyProperties.SCHEMA) @Pattern(regexp = "schema|rls") String isolation) {

    /** Isolation by a schema per tenant: the tenant data path. */
    public static final String SCHEMA = "schema";
    /** Identity-only tenancy: the service isolates rows itself (R20). */
    public static final String RLS = "rls";

    public TenancyProperties {
        tenantRoutes = tenantRoutes == null ? List.of("/api/**") : List.copyOf(tenantRoutes);
        platformRoutes = platformRoutes == null ? List.of() : List.copyOf(platformRoutes);
        directory = directory == null ? new Directory(null, null, null) : directory;
        tenantTaggedMetrics = tenantTaggedMetrics == null ? List.of("http.server.requests") : List.copyOf(tenantTaggedMetrics);
        databases = databases == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(databases));
        isolation = isolation == null ? SCHEMA : isolation;
    }

    /** Whether tenants are placed in schemas ({@code isolation=schema}): false for identity-only tenancy (R20). */
    public boolean placesTenants() {
        return SCHEMA.equals(isolation);
    }

    /**
     * {@code elioo.tenancy.directory.*}: the tenant directory's source (R2).
     *
     * @param source {@code kafka} (default): the topic, read by every instance from its start; {@code file}: a JSON
     *               array of the same records, for tests and local runs
     * @param topic  the topic of the {@code kafka} source; default {@code platform.tenant.v1}
     * @param file   the JSON array of the {@code file} source, a Spring resource location ({@code classpath:...})
     */
    public record Directory(
            @NotNull @Pattern(regexp = "^(kafka|file)$") String source,
            @NotNull String topic,
            String file) {

        public Directory {
            source = source == null ? "kafka" : source;
            topic = topic == null ? "platform.tenant.v1" : topic;
        }
    }

    /** Whether the route (a request path, or a mapped route pattern) is a tenant route. Both lists matching is refused at start. */
    public boolean isTenantRoute(String path) {
        return matchesAny(tenantRoutes, path);
    }

    /** Whether the route is a platform route: it never binds a tenant. */
    public boolean isPlatformRoute(String path) {
        return matchesAny(platformRoutes, path);
    }

    static boolean matchesAny(List<String> patterns, String path) {
        PathContainer container = PathContainer.parsePath(path);
        return patterns.stream().map(PathPatternParser.defaultInstance::parse).anyMatch(pattern -> pattern.matches(container));
    }

    /** Whether the pattern, read as a route, is matched by a route pattern. */
    static boolean matches(String pattern, String route) {
        PathPattern parsed = PathPatternParser.defaultInstance.parse(pattern);
        return parsed.matches(PathContainer.parsePath(route));
    }
}

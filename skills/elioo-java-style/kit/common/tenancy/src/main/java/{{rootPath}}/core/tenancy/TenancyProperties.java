package {{root}}.core.tenancy;

import java.util.List;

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
 */
@ConfigurationProperties("elioo.tenancy")
@Validated
public record TenancyProperties(
        boolean enabled,
        @NotNull @Pattern(regexp = "^[a-z][a-z0-9_]{0,24}$") String context,
        @DefaultValue("/api/**") List<String> tenantRoutes,
        @DefaultValue List<String> platformRoutes) {

    public TenancyProperties {
        tenantRoutes = tenantRoutes == null ? List.of("/api/**") : List.copyOf(tenantRoutes);
        platformRoutes = platformRoutes == null ? List.of() : List.copyOf(platformRoutes);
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

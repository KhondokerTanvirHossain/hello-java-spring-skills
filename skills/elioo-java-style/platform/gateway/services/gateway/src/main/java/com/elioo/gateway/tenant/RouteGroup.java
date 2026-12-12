package com.elioo.gateway.tenant;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;

import org.springframework.http.server.PathContainer;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/**
 * One route group of the tenancy settings: which paths (and hosts) are tenant routes, and how callers are told apart.
 * {@link RouteGroups} checks the settings; a group with {@code platform} true carries platform routes: no tenant is
 * resolved or bound for it and the tenant rate layer is skipped.
 */
public record RouteGroup(@NotBlank String name, TenantMode mode, boolean platform, boolean tenantHosts,
        List<String> hosts, @NotEmpty List<String> paths) {

    private static final PathPatternParser PARSER = new PathPatternParser();
    private static final Map<String, PathPattern> PARSED = new ConcurrentHashMap<>();

    public RouteGroup {
        hosts = hosts == null ? List.of() : List.copyOf(hosts);
        paths = paths == null ? List.of() : List.copyOf(paths);
    }

    /**
     * True when the host side holds ({@code tenantHosts} and a tenant's host, or {@code hosts} names the host name
     * without regard to case, or {@code *}) and some path pattern matches the raw path.
     */
    public boolean matches(String hostName, boolean isTenantHost, String rawPath) {
        return hostMatches(hostName, isTenantHost) && pathMatches(rawPath);
    }

    boolean hostMatches(String hostName, boolean isTenantHost) {
        if (tenantHosts && isTenantHost) {
            return true;
        }
        if (hosts.contains("*")) {
            return true;
        }
        return hostName != null && hosts.stream().anyMatch(host -> host.equalsIgnoreCase(hostName));
    }

    private boolean pathMatches(String rawPath) {
        if (rawPath == null) {
            return false;
        }
        PathContainer path = PathContainer.parsePath(rawPath);
        return paths.stream().anyMatch(pattern -> parse(pattern).matches(path));
    }

    /** Parses a path pattern; a pattern that does not parse is a settings mistake. */
    static PathPattern parse(String pattern) {
        return PARSED.computeIfAbsent(pattern, PARSER::parse);
    }

    /**
     * Names each field it shows, so a field added later (a secret, say) is not printed until it is added here; it
     * reaches logs through {@link TenancyProperties#toString()} (D17, P32).
     */
    @Override
    public String toString() {
        return "RouteGroup[name=" + name + ", mode=" + mode + ", platform=" + platform + ", tenantHosts=" + tenantHosts
                + ", hosts=" + hosts + ", paths=" + paths + "]";
    }
}

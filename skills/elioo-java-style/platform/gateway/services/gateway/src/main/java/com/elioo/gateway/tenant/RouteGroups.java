package com.elioo.gateway.tenant;

import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The route groups, checked once at startup. A request belongs to the first group, in configured order, whose host
 * side and path side both match. Any mistake in the settings stops the gateway, naming the group and the setting.
 */
public final class RouteGroups {

    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9]*(-[a-z0-9]+)*");
    private static final String API_PREFIX = "/api/";

    private final List<RouteGroup> groups;
    private final String baseHost;

    /** @param publicBaseUrl the gateway's public address, whose host is always a known host; may be null */
    public RouteGroups(List<RouteGroup> groups, URI publicBaseUrl) {
        this.groups = List.copyOf(groups);
        this.baseHost = publicBaseUrl == null || publicBaseUrl.getHost() == null
                ? null : publicBaseUrl.getHost().toLowerCase(Locale.ROOT);
        Set<String> names = new HashSet<>();
        for (RouteGroup group : this.groups) {
            check(group, names);
        }
    }

    private static void check(RouteGroup group, Set<String> names) {
        String name = group.name();
        if (name == null || !NAME.matcher(name).matches()) {
            throw refuse(name, "name", "is lower-kebab-case");
        }
        if (!names.add(name)) {
            throw refuse(name, "name", "is used by two groups");
        }
        if (group.platform() == (group.mode() != null)) {
            throw refuse(name, "mode", "is set exactly when platform is not true: either a mode or platform: true");
        }
        if (!group.tenantHosts() && group.hosts().isEmpty()) {
            throw refuse(name, "hosts", "names no host: set tenant-hosts: true or list hosts (\"*\" is any host)");
        }
        if (group.hosts().stream().anyMatch(host -> host == null || host.isBlank())) {
            throw refuse(name, "hosts", "holds a blank host");
        }
        if (group.paths().isEmpty()) {
            throw refuse(name, "paths", "is empty");
        }
        for (String path : group.paths()) {
            if (path == null || !path.startsWith(API_PREFIX)) {
                throw refuse(name, "paths", "must start with /api/: " + path);
            }
            try {
                RouteGroup.parse(path);
            } catch (RuntimeException e) {
                throw refuse(name, "paths", "is not a path pattern: " + path);
            }
        }
    }

    private static IllegalStateException refuse(String name, String setting, String problem) {
        return new IllegalStateException(
                "elioo.gateway.tenancy.groups: group '" + name + "', setting '" + setting + "' " + problem);
    }

    /** The first group whose host side and path side both match, in configured order. */
    public Optional<RouteGroup> match(String hostName, boolean isTenantHost, String rawPath) {
        return groups.stream().filter(group -> group.matches(hostName, isTenantHost, rawPath)).findFirst();
    }

    /** A tenant host, a host some group names (or {@code *}), or the base URL's host. */
    public boolean knownHost(String hostName, boolean isTenantHost) {
        if (isTenantHost) {
            return true;
        }
        if (hostName == null) {
            return false;
        }
        if (baseHost != null && baseHost.equalsIgnoreCase(hostName)) {
            return true;
        }
        return groups.stream().anyMatch(group -> group.hostMatches(hostName, false));
    }

    /**
     * The base URL's host, or a host some group names by name ({@code *} does not count): known to be no tenant's host
     * without reading the directory.
     */
    public boolean namedHost(String hostName) {
        if (hostName == null) {
            return false;
        }
        if (baseHost != null && baseHost.equalsIgnoreCase(hostName)) {
            return true;
        }
        return groups.stream().anyMatch(group -> group.hosts().stream().anyMatch(host -> host.equalsIgnoreCase(hostName)));
    }

    /** True when some group is in this mode. */
    public boolean anyMode(TenantMode mode) {
        return groups.stream().anyMatch(group -> group.mode() == mode);
    }
}

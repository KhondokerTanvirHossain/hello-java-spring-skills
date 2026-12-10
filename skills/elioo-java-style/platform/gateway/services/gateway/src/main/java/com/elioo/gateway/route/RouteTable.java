package com.elioo.gateway.route;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.util.unit.DataSize;

import com.elioo.gateway.auth.keycloak.KeycloakEndpoints;
import com.elioo.gateway.auth.keycloak.KnownRealms;
import com.elioo.gateway.edge.Hosts;
import com.elioo.gateway.route.GatewayProperties.RouteRateLimit;
import com.elioo.gateway.route.GatewayProperties.ServiceRoute;

/**
 * Turns a request into its {@link RouteTarget}, from configuration alone: the service from the path,
 * a slow route if one matches, else the version's deployment, else the service. The flags server and
 * the management port are never targets.
 */
@Component
public class RouteTable {

    static final String AUTH_HOST_ROUTE = "auth-host";
    /** A path role that names no service role: the management endpoints are never routed. */
    private static final String ACTUATOR = "actuator";

    private final GatewayProperties gateway;
    private final Optional<KeycloakEndpoints> keycloak;
    private final KnownRealms realms;
    private final Map<String, ParsedService> services = new LinkedHashMap<>();

    public RouteTable(GatewayProperties gateway, Optional<KeycloakEndpoints> keycloak) {
        this(gateway, keycloak, keycloak.map(k -> KnownRealms.only(k.realm())).orElse(realm -> false));
    }

    @Autowired
    public RouteTable(GatewayProperties gateway, Optional<KeycloakEndpoints> keycloak, KnownRealms realms) {
        this.gateway = gateway;
        this.keycloak = keycloak;
        this.realms = realms;
        gateway.services().forEach((name, route) -> services.put(name, new ParsedService(route)));
    }

    public Optional<RouteTarget> resolve(ServerHttpRequest request) {
        String rawPath = request.getURI().getRawPath();
        if (Hosts.isAuthHost(request, keycloak)) {
            return keycloak.filter(k -> AuthHostAllowlist.allowed(rawPath, realms))
                    .map(k -> authHostTarget(k, gateway.maxBodySize()));
        }
        return ApiPath.parse(rawPath)
                .filter(path -> !ACTUATOR.equals(path.role()))
                .flatMap(path -> Optional.ofNullable(services.get(path.service()))
                        .map(service -> resolveService(path, service, request.getMethod(), rawPath)));
    }

    /** Every distinct target: the services, their versions, their slow routes and the auth host. */
    public List<RouteTarget> targets() {
        List<RouteTarget> targets = new ArrayList<>();
        services.forEach((name, service) -> {
            ServiceRoute route = service.route();
            Duration timeout = serviceTimeout(route);
            targets.add(target(name, route.uri(), timeout, gateway.maxBodySize(), Optional.empty(), false));
            route.versions().forEach((key, uri) ->
                    targets.add(target(name + "-" + key, uri, timeout, gateway.maxBodySize(), Optional.empty(), false)));
            service.slowRoutes().forEach((key, slow) ->
                    targets.add(target(name + ":" + key.text(), slowUri(name, route, key), slow, gateway.maxBodySize(),
                            Optional.empty(), false)));
        });
        keycloak.ifPresent(k -> targets.add(authHostTarget(k, gateway.maxBodySize())));
        return List.copyOf(targets);
    }

    private RouteTarget resolveService(ApiPath path, ParsedService service, HttpMethod method, String rawPath) {
        ServiceRoute route = service.route();
        String version = "v" + path.version();
        URI uri = route.versions().getOrDefault(version, route.uri());
        Duration timeout = serviceTimeout(route);
        String routeId = route.versions().containsKey(version) ? path.service() + "-" + version : path.service();
        for (Map.Entry<RouteKey, Duration> slow : service.slowRoutes().entrySet()) {
            if (slow.getKey().matches(method, rawPath)) {
                routeId = path.service() + ":" + slow.getKey().text();
                uri = slowUri(path.service(), route, slow.getKey());
                timeout = slow.getValue();
                break;
            }
        }
        DataSize bodyLimit = service.bodyLimits().entrySet().stream()
                .filter(e -> e.getKey().matches(method, rawPath)).map(Map.Entry::getValue).findFirst()
                .orElse(gateway.maxBodySize());
        Optional<RouteRateLimit> rateLimit = service.rateLimits().entrySet().stream()
                .filter(e -> e.getKey().matches(method, rawPath)).map(Map.Entry::getValue).findFirst();
        return new RouteTarget(routeId, uri, timeout, bodyLimit, rateLimit, path.isPublic(), false);
    }

    /** The version's deployment when the slow key's literal prefix names a configured version, else the base. */
    private static URI slowUri(String service, ServiceRoute route, RouteKey key) {
        String prefix = "/api/v";
        String text = key.text();
        int at = text.indexOf(' ') + 1;
        String path = text.substring(at);
        if (path.startsWith(prefix)) {
            int slash = path.indexOf('/', prefix.length());
            if (slash > 0 && path.startsWith("/" + service + "/", slash)) {
                URI version = route.versions().get("v" + path.substring(prefix.length(), slash));
                if (version != null) {
                    return version;
                }
            }
        }
        return route.uri();
    }

    private Duration serviceTimeout(ServiceRoute route) {
        return route.responseTimeout() != null ? route.responseTimeout() : gateway.defaultResponseTimeout();
    }

    private RouteTarget target(String id, URI uri, Duration timeout, DataSize bodyLimit,
            Optional<RouteRateLimit> rateLimit, boolean publicRoute) {
        return new RouteTarget(id, uri, timeout, bodyLimit, rateLimit, publicRoute, false);
    }

    private RouteTarget authHostTarget(KeycloakEndpoints k, DataSize bodyLimit) {
        return new RouteTarget(AUTH_HOST_ROUTE, k.internalUrl(), gateway.defaultResponseTimeout(), bodyLimit,
                Optional.empty(), true, true);
    }

    /** A service's keys, parsed once. */
    private record ParsedService(ServiceRoute route, Map<RouteKey, Duration> slowRoutes,
            Map<RouteKey, DataSize> bodyLimits, Map<RouteKey, RouteRateLimit> rateLimits) {

        ParsedService(ServiceRoute route) {
            this(route, parse(route.slowRoutes()), parse(route.bodyLimits()), parse(route.rateLimit()));
        }

        private static <V> Map<RouteKey, V> parse(Map<String, V> source) {
            Map<RouteKey, V> parsed = new LinkedHashMap<>();
            source.forEach((key, value) -> parsed.put(RouteKey.parse(key), value));
            return parsed;
        }
    }
}

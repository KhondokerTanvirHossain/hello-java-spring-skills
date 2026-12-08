package com.elioo.gateway.tenant;

import java.net.InetSocketAddress;
import java.util.Optional;

import org.springframework.core.Ordered;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.elioo.gateway.edge.GatewayAttributes;
import com.elioo.gateway.route.RouteTarget;

import reactor.core.publisher.Mono;

/**
 * Tells tenant hosts and route groups on the app host. A request to a host nobody knows, or to a non-public route
 * no group holds, loses its route target and ends 404 like an unknown path, with no token check. Does nothing on
 * the auth host.
 */
public class TenantRouteFilter implements WebFilter, Ordered {

    private final TenantDirectory directory;
    private final RouteGroups groups;

    public TenantRouteFilter(TenantDirectory directory, RouteGroups groups) {
        this.directory = directory;
        this.groups = groups;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (Boolean.TRUE.equals(exchange.getAttribute(GatewayAttributes.AUTH_HOST))) {
            return chain.filter(exchange);
        }
        String hostName = hostName(exchange);
        Optional<TenantRecord> tenant = directory.byHost(hostName);
        tenant.ifPresent(record -> exchange.getAttributes().put(GatewayAttributes.HOST_TENANT, record));
        if (!groups.knownHost(hostName, tenant.isPresent())) {
            exchange.getAttributes().remove(GatewayAttributes.ROUTE_TARGET);
            return chain.filter(exchange);
        }
        Object target = exchange.getAttribute(GatewayAttributes.ROUTE_TARGET);
        if (target instanceof RouteTarget chosen && !chosen.publicRoute()) {
            Optional<RouteGroup> group =
                    groups.match(hostName, tenant.isPresent(), exchange.getRequest().getPath().value());
            if (group.isPresent()) {
                exchange.getAttributes().put(GatewayAttributes.ROUTE_GROUP, group.get());
            } else {
                exchange.getAttributes().remove(GatewayAttributes.ROUTE_TARGET);
            }
        }
        return chain.filter(exchange);
    }

    /** The Host header's name without its port; the directory and the groups compare it without regard to case. */
    private static String hostName(ServerWebExchange exchange) {
        InetSocketAddress host = exchange.getRequest().getHeaders().getHost();
        return host == null ? null : host.getHostString();
    }

    /** After {@code RouteResolveFilter} (+5) has put the route target, before the token check. */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 12;
    }
}

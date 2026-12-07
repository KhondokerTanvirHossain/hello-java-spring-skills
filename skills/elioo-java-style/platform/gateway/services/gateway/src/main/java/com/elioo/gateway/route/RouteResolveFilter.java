package com.elioo.gateway.route;

import java.util.Optional;

import org.springframework.core.Ordered;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.elioo.gateway.auth.keycloak.KeycloakEndpoints;
import com.elioo.gateway.edge.GatewayAttributes;
import com.elioo.gateway.edge.Hosts;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

/** Resolves the request's target once, ahead of every other filter, for them and for the route predicate. */
@Component
@RequiredArgsConstructor
public class RouteResolveFilter implements WebFilter, Ordered {

    private final RouteTable routeTable;
    private final Optional<KeycloakEndpoints> keycloak;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        exchange.getAttributes().put(GatewayAttributes.AUTH_HOST, Hosts.isAuthHost(request, keycloak));
        routeTable.resolve(request)
                .ifPresent(target -> exchange.getAttributes().put(GatewayAttributes.ROUTE_TARGET, target));
        return chain.filter(exchange);
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 5;
    }
}

package com.elioo.gateway.edge;

import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.elioo.gateway.route.RouteTarget;

import reactor.core.publisher.Mono;

/**
 * The response headers the gateway owns (P49). On the app host: the five security headers on every
 * response, refusals and a service's own answer alike, and {@code Cache-Control: no-store} on routes
 * that needed a token (a service's own value is replaced there only). On the auth host nothing is
 * added: Keycloak's headers pass untouched. Written in {@code beforeCommit}, so they land after a
 * service's headers and before the response goes out.
 */
@Component
public class SecurityHeadersFilter implements WebFilter, Ordered {

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (!Boolean.TRUE.equals(exchange.getAttribute(GatewayAttributes.AUTH_HOST))) {
            exchange.getResponse().beforeCommit(() -> {
                write(exchange);
                return Mono.empty();
            });
        }
        return chain.filter(exchange);
    }

    private static void write(ServerWebExchange exchange) {
        ServerHttpResponse response = exchange.getResponse();
        HttpHeaders headers = response.getHeaders();
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("Strict-Transport-Security", "max-age=31536000");
        headers.set("X-Frame-Options", "DENY");
        headers.set("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'");
        RouteTarget target = exchange.getAttribute(GatewayAttributes.ROUTE_TARGET);
        if (target != null && !target.publicRoute()) {
            headers.set(HttpHeaders.CACHE_CONTROL, "no-store");
        }
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 15;
    }
}

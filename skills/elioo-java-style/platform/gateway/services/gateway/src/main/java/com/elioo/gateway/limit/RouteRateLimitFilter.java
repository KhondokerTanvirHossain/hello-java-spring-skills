package com.elioo.gateway.limit;

import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import com.elioo.gateway.core.validation.ErrorCode;
import com.elioo.gateway.edge.GatewayAttributes;
import com.elioo.gateway.error.Refusals;
import com.elioo.gateway.route.RouteTarget;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

/**
 * Layer 4: a route that is configured with a {@code rate-limit} counts its requests per user (per client IP
 * on a public route). The key carries the limit's own value, so two limits on one service never share a
 * bucket whose size one of them would change. With a tenant the user is scoped to it, as in the user layer.
 */
@Component
@RequiredArgsConstructor
public class RouteRateLimitFilter implements GlobalFilter, Ordered {

    private final RateLayers layers;
    private final Refusals refusals;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        RouteTarget target = exchange.getAttribute(GatewayAttributes.ROUTE_TARGET);
        if (target == null || target.rateLimit().isEmpty()) {
            return chain.filter(exchange);
        }
        String userId = exchange.getAttribute(GatewayAttributes.USER_ID);
        String who = userId != null ? UserRateLimitFilter.scoped(exchange, userId)
                : ClientKeys.canonical(exchange.getAttribute(GatewayAttributes.CLIENT_IP));
        var limit = target.rateLimit().get();
        String key = "route:" + target.routeId() + ":" + limit.perUserPerMinute() + ":" + who;
        return layers.route(limit).check(key)
                .flatMap(decision -> decision.allowed() ? chain.filter(exchange)
                        : refusals.refuse(exchange, ErrorCode.RATE_LIMITED, decision.retryAfter()));
    }

    @Override
    public int getOrder() {
        return -40;
    }
}

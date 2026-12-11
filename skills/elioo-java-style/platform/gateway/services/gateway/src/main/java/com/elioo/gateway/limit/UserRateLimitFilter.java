package com.elioo.gateway.limit;

import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import com.elioo.gateway.core.validation.ErrorCode;
import com.elioo.gateway.edge.GatewayAttributes;
import com.elioo.gateway.error.Refusals;
import com.elioo.gateway.tenant.TenantRecord;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

/**
 * Layer 3: a request with a user (an active token's {@code sub}) counts against that user, whatever its IP. With a
 * tenant (tenancy on) the key carries its slug too, {@code user:<slug>:<user>}: a subject reference ({@code ref:<id>})
 * is unique only inside its tenant, so two partners naming one reference never share a bucket.
 */
@Component
@RequiredArgsConstructor
public class UserRateLimitFilter implements GlobalFilter, Ordered {

    private final RateLayers layers;
    private final Refusals refusals;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String userId = exchange.getAttribute(GatewayAttributes.USER_ID);
        if (userId == null) {
            return chain.filter(exchange);
        }
        return layers.user().check("user:" + scoped(exchange, userId))
                .flatMap(decision -> decision.allowed() ? chain.filter(exchange)
                        : refusals.refuse(exchange, ErrorCode.RATE_LIMITED, decision.retryAfter()));
    }

    /** The user as the layers key it: {@code <slug>:<user>} with a tenant, the user alone without (tenancy off). */
    static String scoped(ServerWebExchange exchange, String userId) {
        TenantRecord tenant = exchange.getAttribute(GatewayAttributes.TENANT);
        return tenant == null ? userId : tenant.id() + ":" + userId;
    }

    @Override
    public int getOrder() {
        return -50;
    }
}

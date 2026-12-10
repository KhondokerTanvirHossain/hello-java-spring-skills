package com.elioo.gateway.limit;

import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.web.server.ServerWebExchange;

import com.elioo.gateway.core.validation.ErrorCode;
import com.elioo.gateway.edge.GatewayAttributes;
import com.elioo.gateway.error.Refusals;
import com.elioo.gateway.limit.LimitProperties.Rate;
import com.elioo.gateway.tenant.TenantRecord;

import reactor.core.publisher.Mono;

/**
 * The tenant layer (tenancy on): a request of a tenant counts against the tenant's bucket, whoever the user. It
 * runs after the IP layers and before the user layer, and only when the token check set the tenant.
 */
public class TenantRateLimitFilter implements GlobalFilter, Ordered {

    private final RateLayers layers;
    private final Refusals refusals;
    private final Rate fallback;

    public TenantRateLimitFilter(RateLayers layers, Refusals refusals, LimitProperties limits) {
        this.layers = layers;
        this.refusals = refusals;
        this.fallback = limits.tenant();
    }

    /** {@code requestsPerSecond} {@code n} is {@code n} a second with a burst of {@code 2n}; with none, the configured rate. */
    public static Rate forTenant(TenantRecord tenant, Rate fallback) {
        return tenant.requestsPerSecond().isPresent()
                ? new Rate(tenant.requestsPerSecond().getAsInt(), 2 * tenant.requestsPerSecond().getAsInt(), 1)
                : fallback;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        TenantRecord tenant = exchange.getAttribute(GatewayAttributes.TENANT);
        if (tenant == null) {
            return chain.filter(exchange);
        }
        return layers.tenant(forTenant(tenant, fallback)).check("tenant:" + tenant.id())
                .flatMap(decision -> decision.allowed() ? chain.filter(exchange)
                        : refusals.refuse(exchange, ErrorCode.RATE_LIMITED, decision.retryAfter()));
    }

    @Override
    public int getOrder() {
        return -60;
    }
}

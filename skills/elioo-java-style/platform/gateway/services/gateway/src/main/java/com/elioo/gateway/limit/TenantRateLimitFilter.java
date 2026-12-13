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

    /**
     * {@code requestsPerSecond} {@code n} is {@code n} a second with a burst of {@code 2n} (at most {@code Integer.MAX_VALUE}:
     * the registry's schema sets no upper bound, and an overflow would refuse every request of the tenant); with none,
     * the configured rate.
     */
    public static Rate forTenant(TenantRecord tenant, Rate fallback) {
        if (tenant.requestsPerSecond().isEmpty()) {
            return fallback;
        }
        int n = tenant.requestsPerSecond().getAsInt();
        return new Rate(n, (int) Math.min(Integer.MAX_VALUE, 2L * n), 1);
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

package com.elioo.gateway.limit;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Component;

import com.elioo.gateway.limit.LimitProperties.Rate;
import com.elioo.gateway.route.GatewayProperties.RouteRateLimit;

import io.micrometer.core.instrument.MeterRegistry;

/** The four layers' buckets, each with its own limiter and rate. */
@Component
public class RateLayers {

    private final ApplicationContext context;
    private final MeterRegistry meters;
    private final RateLayer ip;
    private final RateLayer signIn;
    private final RateLayer user;
    private final Map<Integer, RateLayer> routes = new ConcurrentHashMap<>();
    private final Map<Rate, RateLayer> tenants = new ConcurrentHashMap<>();

    public RateLayers(ApplicationContext context, MeterRegistry meters, LimitProperties limits) {
        this.context = context;
        this.meters = meters;
        this.ip = create("ip", limits.ip());
        this.signIn = create("signin", limits.signIn());
        this.user = create("user", limits.user());
    }

    public RateLayer ip() {
        return ip;
    }

    public RateLayer signIn() {
        return signIn;
    }

    public RateLayer user() {
        return user;
    }

    /** Layer 4: one bucket shape per distinct requests-a-minute value. */
    public RateLayer route(RouteRateLimit limit) {
        return routes.computeIfAbsent(limit.perUserPerMinute(),
                n -> create("route", LimitProperties.perMinute(n)));
    }

    /**
     * The tenant layer: one limiter per distinct rate. The rates are few (the default and what the registry's
     * records set), and a tenant changing its limit only adds one more; like the route layer's, the map is not
     * trimmed.
     */
    public RateLayer tenant(Rate rate) {
        return tenants.computeIfAbsent(rate, r -> create("tenant", r));
    }

    private RateLayer create(String layer, Rate rate) {
        RedisRateLimiter limiter = new RedisRateLimiter(rate.replenishRate(), rate.burstCapacity(),
                rate.requestedTokens());
        limiter.setApplicationContext(context);
        return new RateLayer(layer, limiter, rate, meters);
    }
}

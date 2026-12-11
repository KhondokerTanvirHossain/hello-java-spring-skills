package com.elioo.gateway.limit;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The rate limits of layers 1 to 3 (P49), one token bucket each. Layer 4 is configured per route, in
 * the route table. A layer left out keeps its default: per IP 50/s with a burst of 100, per IP on
 * credential submission 60 a minute, per user 20/s with a burst of 40. The tenant layer (tenancy on, between the IP layers and the user
 * layer) is 100/s with a burst of 200 for a tenant whose record sets no limit of its own.
 */
@ConfigurationProperties("elioo.gateway.rate-limits")
public record LimitProperties(Rate ip, Rate signIn, Rate user, Rate tenant) {

    /** The settings without the tenant layer's own (tenancy off, or a test): the tenant rate is its default. */
    public LimitProperties(Rate ip, Rate signIn, Rate user) {
        this(ip, signIn, user, null);
    }

    @ConstructorBinding
    public LimitProperties {
        ip = ip == null ? new Rate(50, 100, 1) : ip;
        signIn = signIn == null ? new Rate(1, 60, 1) : signIn;
        user = user == null ? new Rate(20, 40, 1) : user;
        tenant = tenant == null ? new Rate(100, 200, 1) : tenant;
    }

    /**
     * {@code replenishRate} tokens a second up to {@code burstCapacity}; a request costs
     * {@code requestedTokens}.
     */
    public record Rate(int replenishRate, int burstCapacity, @DefaultValue("1") int requestedTokens) {

        public Rate {
            if (replenishRate < 1 || burstCapacity < 1 || requestedTokens < 1) {
                throw new IllegalArgumentException("A rate is positive in every part: " + replenishRate + "/"
                        + burstCapacity + "/" + requestedTokens);
            }
        }
    }

    /** {@code n} requests a minute, with a burst of {@code n}: a request costs 60 tokens, which refill at {@code n} a second. */
    public static Rate perMinute(int n) {
        return new Rate(n, 60 * n, 60);
    }
}

package com.elioo.gateway.limit;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;

import com.elioo.gateway.limit.LimitProperties.Rate;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * One rate-limit layer on a Redis token bucket. Redis failing, or not answering within 200 ms, lets the
 * request through and counts it: a limiter that is down must never take the gateway down, and a Redis
 * that hangs must never slow mobile traffic by more than that.
 */
@Slf4j
public final class RateLayer {

    static final Duration GIVE_UP_AFTER = Duration.ofMillis(200);
    private static final String REMAINING = "X-RateLimit-Remaining";

    private final String layer;
    private final RedisRateLimiter limiter;
    private final Duration retryAfter;
    private final MeterRegistry meters;
    private final AtomicBoolean outage = new AtomicBoolean();

    /** The limiter must have been built with {@code rate} as its default; the layer name tags the metrics. */
    public RateLayer(String layer, RedisRateLimiter limiter, Rate rate, MeterRegistry meters) {
        this.layer = layer;
        this.limiter = limiter;
        this.meters = meters;
        long seconds = (rate.requestedTokens() + rate.replenishRate() - 1L) / rate.replenishRate();
        this.retryAfter = Duration.ofSeconds(Math.max(1, seconds));
    }

    public Mono<RateDecision> check(String key) {
        return Mono.defer(() -> limiter.isAllowed(layer, key))
                .timeout(GIVE_UP_AFTER)
                .map(response -> {
                    Map<String, String> headers = response.getHeaders();
                    if ("-1".equals(headers.get(REMAINING))) {
                        return failOpen("the limiter reported an error");
                    }
                    recovered();
                    if (response.isAllowed()) {
                        return new RateDecision(true, Duration.ZERO, false);
                    }
                    meters.counter("gateway.ratelimit.refused", "layer", layer).increment();
                    return new RateDecision(false, retryAfter, false);
                })
                .onErrorResume(error -> Mono.just(failOpen(error.getClass().getSimpleName())));
    }

    private RateDecision failOpen(String reason) {
        meters.counter("gateway.ratelimit.failopen", "layer", layer).increment();
        if (outage.compareAndSet(false, true)) {
            log.warn("Rate limit layer {} cannot reach Redis ({}): requests go through until it answers", layer, reason);
        }
        return new RateDecision(true, Duration.ZERO, true);
    }

    private void recovered() {
        if (outage.compareAndSet(true, false)) {
            log.info("Rate limit layer {} reaches Redis again", layer);
        }
    }
}

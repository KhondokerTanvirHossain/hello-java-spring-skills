package com.elioo.gateway.resilience;

import java.time.Duration;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cloud.circuitbreaker.resilience4j.ReactiveResilience4JCircuitBreakerFactory;
import org.springframework.cloud.client.circuitbreaker.Customizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.elioo.gateway.route.RouteTable;
import com.elioo.gateway.route.RouteTarget;

import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig.SlidingWindowType;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.github.resilience4j.timelimiter.TimeLimiterConfig;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * One breaker and one time limiter per route target, named by the route id: a service, a version's
 * deployment, a slow route. Each is built from its own target's timeout. States are published as
 * {@code resilience4j.circuitbreaker.state}.
 */
@Configuration
@EnableConfigurationProperties(BreakerProperties.class)
public class BreakerConfigs {

    private static final double SLOW_FRACTION = 0.8;
    private static final Duration LIMITER_MARGIN = Duration.ofSeconds(1);

    @Bean
    public Customizer<ReactiveResilience4JCircuitBreakerFactory> upstreamBreakers(RouteTable routeTable,
            BreakerProperties properties, MeterRegistry meters) {
        return factory -> {
            CircuitBreakerRegistry registry = factory.getCircuitBreakerRegistry();
            TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(registry).bindTo(meters);
            for (RouteTarget target : routeTable.targets()) {
                CircuitBreakerConfig breaker = breakerConfig(properties, target.responseTimeout());
                TimeLimiterConfig limiter = TimeLimiterConfig.custom()
                        .timeoutDuration(target.responseTimeout().plus(LIMITER_MARGIN))
                        .cancelRunningFuture(true).build();
                factory.configure(builder -> builder.circuitBreakerConfig(breaker).timeLimiterConfig(limiter),
                        target.routeId());
                registry.circuitBreaker(target.routeId(), breaker);
            }
        };
    }

    /**
     * Failures: connect errors, timeouts (the route's response timeout, the time limiter's, Netty's; see
     * {@link UpstreamFailures}), and an upstream 502 or 504. Slow: over 80 % of the timeout.
     */
    static CircuitBreakerConfig breakerConfig(BreakerProperties p, Duration responseTimeout) {
        return CircuitBreakerConfig.custom()
                .slidingWindowType(SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(p.window())
                .minimumNumberOfCalls(p.minimumCalls())
                .failureRateThreshold(p.failureRate())
                .slowCallRateThreshold(p.slowRate())
                .slowCallDurationThreshold(Duration.ofMillis((long) (responseTimeout.toMillis() * SLOW_FRACTION)))
                .waitDurationInOpenState(p.open())
                .permittedNumberOfCallsInHalfOpenState(p.trialCalls())
                .recordException(UpstreamFailures::isRecorded)
                .recordResult(r -> r instanceof Integer s && (s == 502 || s == 504))
                .build();
    }
}

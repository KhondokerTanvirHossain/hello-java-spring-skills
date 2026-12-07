package com.elioo.gateway.auth;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * The token check every caller gets: the provider's check behind the {@code auth-server} breaker.
 * Every unavailable answer counts as a failure; when the breaker is open the answer is
 * {@code Unavailable("breaker-open")} at once. Nothing is thrown: an open breaker must never reach the
 * error handler's generic mapping, because that would answer SERVICE_UNAVAILABLE instead of
 * DOWNSTREAM_UNAVAILABLE.
 */
@Slf4j
public final class GuardedTokenCheck implements TokenCheck {

    public static final String BREAKER_NAME = "auth-server";

    private final TokenCheck delegate;
    private final CircuitBreaker breaker;
    private final MeterRegistry meters;

    public GuardedTokenCheck(TokenCheck delegate, CircuitBreaker authServerBreaker, MeterRegistry meters) {
        this.delegate = delegate;
        this.breaker = authServerBreaker;
        this.meters = meters;
    }

    /** Window 20, judged after 10, opens at 50 % unavailable answers, stays open for {@code openFor}, then 5 trial calls. */
    public static CircuitBreakerConfig breakerConfig(Duration openFor) {
        return CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(20)
                .minimumNumberOfCalls(10)
                .failureRateThreshold(50f)
                .waitDurationInOpenState(openFor)
                .permittedNumberOfCallsInHalfOpenState(5)
                .automaticTransitionFromOpenToHalfOpenEnabled(false)
                .recordResult(result -> result instanceof TokenVerdict.Unavailable)
                .recordExceptions(Throwable.class)
                .build();
    }

    @Override
    public Mono<TokenVerdict> check(String token) {
        return Mono.defer(() -> {
            if (!breaker.tryAcquirePermission()) {
                return Mono.just(count(new TokenVerdict.Unavailable("breaker-open")));
            }
            long start = System.nanoTime();
            return delegate.check(token)
                    .doOnNext(v -> breaker.onResult(System.nanoTime() - start, TimeUnit.NANOSECONDS, v))
                    .onErrorResume(e -> {
                        breaker.onError(System.nanoTime() - start, TimeUnit.NANOSECONDS, e);
                        log.error("Token check failed: {}", e.getClass().getSimpleName());
                        return Mono.just(new TokenVerdict.Unavailable("error"));
                    })
                    .switchIfEmpty(Mono.defer(() -> {
                        breaker.onError(System.nanoTime() - start, TimeUnit.NANOSECONDS,
                                new IllegalStateException("empty"));
                        return Mono.just(new TokenVerdict.Unavailable("empty"));
                    }))
                    .doOnCancel(breaker::releasePermission)
                    .map(this::count);
        });
    }

    private TokenVerdict count(TokenVerdict verdict) {
        String name = switch (verdict) {
            case TokenVerdict.Active _ -> "active";
            case TokenVerdict.Inactive _ -> "inactive";
            case TokenVerdict.Unavailable _ -> "unavailable";
        };
        meters.counter("gateway.tokencheck", "verdict", name).increment();
        return verdict;
    }
}

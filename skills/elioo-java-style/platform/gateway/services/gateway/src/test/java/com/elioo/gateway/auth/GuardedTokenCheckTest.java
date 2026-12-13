package com.elioo.gateway.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import reactor.core.publisher.Mono;

class GuardedTokenCheckTest {

    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicReference<TokenVerdict> answer = new AtomicReference<>(new TokenVerdict.Unavailable("x"));
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private GuardedTokenCheck guarded(Duration openFor) {
        CircuitBreaker breaker = CircuitBreaker.of("auth-server", GuardedTokenCheck.breakerConfig(openFor));
        TokenCheck delegate = token -> {
            calls.incrementAndGet();
            return Mono.just(answer.get());
        };
        return new GuardedTokenCheck(delegate, breaker, meters);
    }

    private TokenVerdict check(GuardedTokenCheck guarded) {
        return guarded.check("t").block(Duration.ofSeconds(2));
    }

    @Test
    void opensAfterUnavailableAnswers() {
        GuardedTokenCheck guarded = guarded(Duration.ofSeconds(10));
        for (int i = 0; i < 10; i++) {
            assertThat(check(guarded)).isEqualTo(new TokenVerdict.Unavailable("x"));
        }

        assertThat(check(guarded)).isEqualTo(new TokenVerdict.Unavailable("breaker-open"));
        assertThat(calls).hasValue(10);
        assertThat(meters.get("gateway.tokencheck").tag("verdict", "unavailable").counter().count())
                .isEqualTo(11.0);
    }

    /** A refusal (the auth server's 4xx to the gateway) is still unavailable, but the auth server is up: no opening. */
    @Test
    void refusedDoesNotOpen() {
        answer.set(new TokenVerdict.Unavailable(TokenVerdict.Unavailable.REFUSED));
        GuardedTokenCheck guarded = guarded(Duration.ofSeconds(10));
        for (int i = 0; i < 30; i++) {
            assertThat(check(guarded)).isEqualTo(new TokenVerdict.Unavailable(TokenVerdict.Unavailable.REFUSED));
        }

        assertThat(calls).hasValue(30);
        assertThat(meters.get("gateway.tokencheck").tag("verdict", "unavailable").counter().count()).isEqualTo(30.0);
    }

    @Test
    void inactiveDoesNotOpen() {
        answer.set(new TokenVerdict.Inactive("expired"));
        GuardedTokenCheck guarded = guarded(Duration.ofSeconds(10));
        for (int i = 0; i < 30; i++) {
            assertThat(check(guarded)).isEqualTo(new TokenVerdict.Inactive("expired"));
        }

        assertThat(calls).hasValue(30);
    }

    @Test
    void thrownErrorIsUnavailableNotAnException() {
        CircuitBreaker breaker = CircuitBreaker.of("auth-server", GuardedTokenCheck.breakerConfig(Duration.ofSeconds(1)));
        GuardedTokenCheck guarded = new GuardedTokenCheck(t -> Mono.error(new IllegalStateException("x")), breaker,
                meters);

        assertThat(check(guarded)).isInstanceOf(TokenVerdict.Unavailable.class);
    }

    @Test
    void closesAfterTrialCalls() throws InterruptedException {
        GuardedTokenCheck guarded = guarded(Duration.ofMillis(200));
        for (int i = 0; i < 10; i++) {
            check(guarded);
        }
        assertThat(check(guarded)).isEqualTo(new TokenVerdict.Unavailable("breaker-open"));

        Thread.sleep(300);
        answer.set(new TokenVerdict.Active("u1"));
        for (int i = 0; i < 5; i++) {
            assertThat(check(guarded)).isEqualTo(new TokenVerdict.Active("u1"));
        }

        assertThat(check(guarded)).isEqualTo(new TokenVerdict.Active("u1"));
        assertThat(calls).hasValue(16);
    }
}

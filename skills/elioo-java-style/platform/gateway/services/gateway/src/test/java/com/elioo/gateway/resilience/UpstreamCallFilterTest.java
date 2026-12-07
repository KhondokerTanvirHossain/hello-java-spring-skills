package com.elioo.gateway.resilience;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.ConnectException;
import java.time.Duration;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.springframework.cloud.client.circuitbreaker.ReactiveCircuitBreaker;
import org.springframework.cloud.client.circuitbreaker.ReactiveCircuitBreakerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.util.unit.DataSize;

import com.elioo.gateway.edge.GatewayAttributes;
import com.elioo.gateway.error.Refusals;
import com.elioo.gateway.route.RouteTarget;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/** The retry rule, on its own: the real chain cannot make a connect failure end in a success. */
@SuppressWarnings({"unchecked", "rawtypes"})
class UpstreamCallFilterTest {

    private final AtomicInteger attempts = new AtomicInteger();
    private final Refusals refusals = mock(Refusals.class);

    private UpstreamCallFilter filter() {
        ReactiveCircuitBreakerFactory factory = mock(ReactiveCircuitBreakerFactory.class);
        ReactiveCircuitBreaker breaker = mock(ReactiveCircuitBreaker.class);
        when(factory.create(any())).thenReturn(breaker);
        when(breaker.run(any(Mono.class), any(Function.class)))
                .thenAnswer(i -> ((Mono) i.getArgument(0)).onErrorResume((Function) i.getArgument(1)));
        return new UpstreamCallFilter(factory, new BreakerProperties(20, 10, 50, 80, Duration.ofSeconds(10), 5), refusals);
    }

    private MockServerWebExchange exchange(HttpMethod method) {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.method(method, "/api/v2/a/b/c").build());
        exchange.getAttributes().put(GatewayAttributes.ROUTE_TARGET, new RouteTarget("a", java.net.URI.create("http://x"),
                Duration.ofSeconds(1), DataSize.ofMegabytes(1), java.util.Optional.empty(), false, false));
        return exchange;
    }

    /** A chain that fails with {@code failure} for the first {@code failures} attempts, then answers 200. */
    private GatewayFilterChain chain(int failures, Throwable failure) {
        return ex -> {
            if (attempts.incrementAndGet() <= failures) {
                return Mono.error(failure);
            }
            ex.getResponse().setStatusCode(HttpStatus.OK);
            return Mono.empty();
        };
    }

    @Test
    void getIsRetriedOnceOnAConnectFailure() {
        StepVerifier.create(filter().filter(exchange(HttpMethod.GET), chain(1, new ConnectException("refused")))).verifyComplete();
        assertThat(attempts).hasValue(2);
    }

    @Test
    void headIsRetriedToo() {
        StepVerifier.create(filter().filter(exchange(HttpMethod.HEAD), chain(1, new ConnectException("refused")))).verifyComplete();
        assertThat(attempts).hasValue(2);
    }

    @Test
    void aSecondConnectFailureIsTheOriginalErrorAfterTwoAttempts() {
        ConnectException refused = new ConnectException("refused");
        StepVerifier.create(filter().filter(exchange(HttpMethod.GET), chain(5, refused))).expectErrorMatches(e -> e == refused).verify();
        assertThat(attempts).hasValue(2);
    }

    @Test
    void postIsNeverRetried() {
        StepVerifier.create(filter().filter(exchange(HttpMethod.POST), chain(1, new ConnectException("refused"))))
                .expectError(ConnectException.class).verify();
        assertThat(attempts).hasValue(1);
    }

    @Test
    void getIsNotRetriedOnATimeout() {
        StepVerifier.create(filter().filter(exchange(HttpMethod.GET), chain(1, new TimeoutException("late"))))
                .expectError(TimeoutException.class).verify();
        assertThat(attempts).hasValue(1);
    }

    @Test
    void anOpenBreakerIsRefusedWithTheOpenDurationAndNoCall() {
        ReactiveCircuitBreakerFactory factory = mock(ReactiveCircuitBreakerFactory.class);
        ReactiveCircuitBreaker breaker = mock(ReactiveCircuitBreaker.class);
        when(factory.create(any())).thenReturn(breaker);
        when(breaker.run(any(Mono.class), any(Function.class))).thenReturn(
                Mono.error(CallNotPermittedException.createCallNotPermittedException(CircuitBreaker.ofDefaults("a"))));
        when(refusals.refuse(any(), any(), any())).thenReturn(Mono.empty());
        UpstreamCallFilter filter = new UpstreamCallFilter(factory,
                new BreakerProperties(20, 10, 50, 80, Duration.ofSeconds(7), 5), refusals);

        StepVerifier.create(filter.filter(exchange(HttpMethod.GET), chain(0, null))).verifyComplete();

        org.mockito.Mockito.verify(refusals).refuse(any(), org.mockito.ArgumentMatchers.eq(com.elioo.gateway.core.validation.ErrorCode.SERVICE_UNAVAILABLE),
                org.mockito.ArgumentMatchers.eq(Duration.ofSeconds(7)));
        assertThat(attempts).hasValue(0);
    }

    @Test
    void aRequestWithNoTargetPassesStraightThrough() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/x").build());
        StepVerifier.create(filter().filter(exchange, chain(0, null))).verifyComplete();
        assertThat(attempts).hasValue(1);
    }
}

package com.elioo.appointment.core.cache;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.ConnectException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.security.CallerContextFilter;
import com.elioo.appointment.core.security.TenantContext;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import reactor.util.context.Context;

/**
 * The cached client (GUIDE §9, accepted: P45): fresh for {@code expire-after-write}, then loaded
 * again; a stale value only for a transient failure within {@code serve-stale-for}, and counted;
 * errors, not-found and empty results never cached. With a tenant in the subscriber's context, an entry is that
 * tenant's (P51).
 */
@DisplayName("ReactiveCachedLookup")
class ReactiveCachedLookupTest {

    private static final String NAME = "device-hub";

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-04T10:00:00Z"));
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ReactiveCachedLookup<String, String> lookup = new ReactiveCachedLookups(new MockEnvironment()
            .withProperty("elioo.cache.device-hub.max-size", "2")
            .withProperty("elioo.cache.device-hub.expire-after-write", "5m")
            .withProperty("elioo.cache.device-hub.serve-stale-for", "1h"), clock, registry)
            .create(NAME);
    private final AtomicInteger loads = new AtomicInteger();

    private Mono<String> load(String key) {
        return Mono.fromSupplier(() -> key + "#" + loads.incrementAndGet());
    }

    private Function<String, Mono<String>> failing(Throwable failure) {
        return key -> Mono.defer(() -> {
            loads.incrementAndGet();
            return Mono.error(failure);
        });
    }

    private double gets(String result) {
        return registry.get("cache.gets").tag("cache", NAME).tag("result", result).functionCounter().count();
    }

    private double staleServed() {
        return registry.get("cache.stale.served").tag("cache", NAME).counter().count();
    }

    private static WebClientRequestException connectionRefused() {
        return new WebClientRequestException(new ConnectException("Connection refused"), HttpMethod.GET,
                URI.create("http://device-hub/readings"), HttpHeaders.EMPTY);
    }

    private static WebClientResponseException status(HttpStatus status) {
        return WebClientResponseException.create(status, status.getReasonPhrase(), HttpHeaders.EMPTY, new byte[0],
                StandardCharsets.UTF_8, null);
    }

    @Test
    @DisplayName("a miss loads, the next get is a hit")
    void missThenHit() {
        StepVerifier.create(lookup.get("p1", this::load)).expectNext("p1#1").verifyComplete();
        StepVerifier.create(lookup.get("p1", this::load)).expectNext("p1#1").verifyComplete();

        assertThat(loads).hasValue(1);
        assertThat(gets("miss")).isEqualTo(1);
        assertThat(gets("hit")).isEqualTo(1);
    }

    @Test
    @DisplayName("nothing happens until the Mono is subscribed")
    void lazyUntilSubscribed() {
        lookup.get("p1", this::load);

        assertThat(loads).hasValue(0);
        assertThat(gets("miss")).isZero();
    }

    @Test
    @DisplayName("past expire-after-write the value is loaded again")
    void expiresAfterWrite() {
        lookup.get("p1", this::load).block();
        clock.advance(Duration.ofMinutes(5).plusSeconds(1));

        StepVerifier.create(lookup.get("p1", this::load)).expectNext("p1#2").verifyComplete();
        assertThat(loads).hasValue(2);
    }

    @Test
    @DisplayName("a transient failure within serve-stale-for answers the old value, counted")
    void staleServedWithinWindowWhenRemoteFails() {
        lookup.get("p1", this::load).block();
        clock.advance(Duration.ofMinutes(10));

        StepVerifier.create(lookup.get("p1", failing(connectionRefused()))).expectNext("p1#1").verifyComplete();
        assertThat(loads).hasValue(2);
        assertThat(staleServed()).isEqualTo(1);
    }

    static Stream<Throwable> transientFailures() {
        return Stream.of(
                connectionRefused(),
                status(HttpStatus.SERVICE_UNAVAILABLE),
                CallNotPermittedException.createCallNotPermittedException(CircuitBreaker.ofDefaults(NAME)),
                new TimeoutException("Did not observe any item or terminal signal within 5000ms"),
                new IllegalStateException("wrapped", connectionRefused()));
    }

    @ParameterizedTest
    @MethodSource("transientFailures")
    @DisplayName("every transient failure, anywhere in the cause chain, may serve a stale value")
    void everyTransientFailureServesStale(Throwable failure) {
        lookup.get("p1", this::load).block();
        clock.advance(Duration.ofMinutes(10));

        StepVerifier.create(lookup.get("p1", failing(failure))).expectNext("p1#1").verifyComplete();
        assertThat(staleServed()).isEqualTo(1);
    }

    @Test
    @DisplayName("past serve-stale-for the failure is rethrown")
    void failsAfterTheStaleWindow() {
        lookup.get("p1", this::load).block();
        clock.advance(Duration.ofHours(1).plusMinutes(5).plusSeconds(1));
        WebClientRequestException failure = connectionRefused();

        StepVerifier.create(lookup.get("p1", failing(failure))).expectErrorSatisfies(e -> assertThat(e).isSameAs(failure))
                .verify();
        assertThat(staleServed()).isZero();
    }

    @Test
    @DisplayName("an empty result is answered and not cached")
    void emptyIsNotCached() {
        Function<String, Mono<String>> nothing = key -> Mono.defer(() -> {
            loads.incrementAndGet();
            return Mono.empty();
        });

        StepVerifier.create(lookup.get("p1", nothing)).verifyComplete();
        StepVerifier.create(lookup.get("p1", nothing)).verifyComplete();
        assertThat(loads).hasValue(2);
    }

    @Test
    @DisplayName("a 404 is rethrown and not cached")
    void errorsAreNotCached() {
        WebClientResponseException failure = status(HttpStatus.NOT_FOUND);

        StepVerifier.create(lookup.get("p1", failing(failure))).expectErrorSatisfies(e -> assertThat(e).isSameAs(failure))
                .verify();
        StepVerifier.create(lookup.get("p1", this::load)).expectNext("p1#2").verifyComplete();
        assertThat(loads).hasValue(2);
    }

    @Test
    @DisplayName("a stale entry and a 404: rethrown, never the stale value")
    void nonTransientErrorNeverServesStale() {
        lookup.get("p1", this::load).block();
        clock.advance(Duration.ofMinutes(10));
        WebClientResponseException failure = status(HttpStatus.NOT_FOUND);

        StepVerifier.create(lookup.get("p1", failing(failure))).expectErrorSatisfies(e -> assertThat(e).isSameAs(failure))
                .verify();
        assertThat(staleServed()).isZero();
    }

    @Test
    @DisplayName("a 404 forgets the value from before: a later outage is not covered by it")
    void notFoundForgetsTheOldValue() {
        lookup.get("p1", this::load).block();
        clock.advance(Duration.ofMinutes(10));
        StepVerifier.create(lookup.get("p1", failing(status(HttpStatus.NOT_FOUND)))).expectError().verify();
        WebClientRequestException outage = connectionRefused();

        StepVerifier.create(lookup.get("p1", failing(outage))).expectErrorSatisfies(e -> assertThat(e).isSameAs(outage))
                .verify();
        assertThat(staleServed()).isZero();
    }

    @Test
    @DisplayName("an empty result forgets the value from before: a later outage is not covered by it")
    void emptyForgetsTheOldValue() {
        lookup.get("p1", this::load).block();
        clock.advance(Duration.ofMinutes(10));
        StepVerifier.create(lookup.get("p1", key -> Mono.empty())).verifyComplete();
        WebClientRequestException outage = connectionRefused();

        StepVerifier.create(lookup.get("p1", failing(outage))).expectErrorSatisfies(e -> assertThat(e).isSameAs(outage))
                .verify();
        assertThat(staleServed()).isZero();
    }

    @Test
    @DisplayName("the cache holds at most max-size entries")
    void sizeIsBounded() {
        lookup.get("p1", this::load).block();
        lookup.get("p2", this::load).block();
        lookup.get("p3", this::load).block();
        lookup.cleanUp();

        assertThat(registry.get("cache.size").tag("cache", NAME).gauge().value()).isLessThanOrEqualTo(2);
    }

    @Test
    @DisplayName("gets, size, evictions and stale serves are measured, tagged with the cache's name")
    void metricsArePresent() {
        assertThat(registry.find("cache.gets").tag("cache", NAME).functionCounters()).isNotEmpty();
        assertThat(registry.find("cache.size").tag("cache", NAME).gauge()).isNotNull();
        assertThat(registry.find("cache.evictions").tag("cache", NAME).functionCounter()).isNotNull();
        assertThat(registry.find("cache.stale.served").tag("cache", NAME).counter()).isNotNull();
    }

    @Nested
    @DisplayName("TenantScope: an entry belongs to the tenant it was loaded for (P51)")
    class TenantScope {

        private Mono<String> get(String tenant) {
            return lookup.get("p1", ReactiveCachedLookupTest.this::load).contextWrite(TenantContext.with(tenant));
        }

        @Test
        @DisplayName("the same key under alpha, then beta, loads twice; under alpha twice, once")
        void cacheKeyIsTenantScoped() {
            StepVerifier.create(get("alpha")).expectNext("p1#1").verifyComplete();
            StepVerifier.create(get("alpha")).expectNext("p1#1").verifyComplete();
            StepVerifier.create(get("beta")).expectNext("p1#2").verifyComplete();

            assertThat(loads).hasValue(2);
        }

        /** {@code cache} as a request of a caller of {@code tenant} (none when null) runs it, with no tenant bound. */
        private Mono<String> asCaller(ReactiveCachedLookup<String, String> cache, String tenant) {
            return cache.get("p1", ReactiveCachedLookupTest.this::load)
                    .contextWrite(Context.of(CallerContextFilter.CALLER_ATTRIBUTE, new Caller("user-a", Set.of(), tenant)));
        }

        @Test
        @DisplayName("with no tenant bound (a platform route, another thread), the key is the caller's tenant: alpha's entry is never beta's")
        void noTenantContextScopesByTheCallersTenant() {
            // Three keys (alpha, beta, none) must all stay: with max-size 2 Caffeine may evict
            // alpha's entry in the background, and the last read would load again.
            ReactiveCachedLookup<String, String> roomy = new ReactiveCachedLookups(new MockEnvironment()
                    .withProperty("elioo.cache.device-hub.max-size", "10")
                    .withProperty("elioo.cache.device-hub.expire-after-write", "5m")
                    .withProperty("elioo.cache.device-hub.serve-stale-for", "1h"), clock, new SimpleMeterRegistry())
                    .create(NAME);

            StepVerifier.create(asCaller(roomy, "alpha")).expectNext("p1#1").verifyComplete();
            StepVerifier.create(asCaller(roomy, "alpha")).expectNext("p1#1").verifyComplete();
            StepVerifier.create(asCaller(roomy, "beta")).expectNext("p1#2").verifyComplete();
            StepVerifier.create(asCaller(roomy, null)).expectNext("p1#3").verifyComplete();
            StepVerifier.create(roomy.get("p1", ReactiveCachedLookupTest.this::load)
                    .contextWrite(TenantContext.with("alpha"))).expectNext("p1#1").verifyComplete();

            assertThat(loads).hasValue(3);
        }

        @Test
        @DisplayName("with no tenant the key is shared as before, and never answered to a tenant")
        void noTenantKeepsTodaysCache() {
            StepVerifier.create(get(null)).expectNext("p1#1").verifyComplete();
            StepVerifier.create(get(null)).expectNext("p1#1").verifyComplete();
            StepVerifier.create(get("alpha")).expectNext("p1#2").verifyComplete();

            assertThat(loads).hasValue(2);
        }
    }
}

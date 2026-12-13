package com.elioo.appointment.core.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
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
import org.springframework.http.HttpStatus;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import com.elioo.appointment.core.security.TenantContext;
import com.elioo.appointment.core.security.TenantJwtAuthenticationToken;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * The cached client (GUIDE §9, accepted: P45): fresh for {@code expire-after-write}, then loaded
 * again; a stale value only for a transient failure within {@code serve-stale-for}, and counted;
 * errors, not-found and empty results never cached. With a tenant bound, an entry is that tenant's (P51).
 */
@DisplayName("CachedLookup")
class CachedLookupTest {

    private static final String NAME = "device-hub";

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-04T10:00:00Z"));
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final CachedLookup<String, String> lookup = new CachedLookups(new MockEnvironment()
            .withProperty("elioo.cache.device-hub.max-size", "2")
            .withProperty("elioo.cache.device-hub.expire-after-write", "5m")
            .withProperty("elioo.cache.device-hub.serve-stale-for", "1h"), clock, registry)
            .create(NAME);
    private final AtomicInteger loads = new AtomicInteger();

    private Optional<String> load(String key) {
        return Optional.of(key + "#" + loads.incrementAndGet());
    }

    private Function<String, Optional<String>> failing(RuntimeException failure) {
        return key -> {
            loads.incrementAndGet();
            throw failure;
        };
    }

    private double gets(String result) {
        return registry.get("cache.gets").tag("cache", NAME).tag("result", result).functionCounter().count();
    }

    private double staleServed() {
        return registry.get("cache.stale.served").tag("cache", NAME).counter().count();
    }

    private static HttpClientErrorException notFound() {
        return HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY, new byte[0],
                StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("a miss loads, the next get is a hit")
    void missThenHit() {
        assertThat(lookup.get("p1", this::load)).contains("p1#1");
        assertThat(lookup.get("p1", this::load)).contains("p1#1");

        assertThat(loads).hasValue(1);
        assertThat(gets("miss")).isEqualTo(1);
        assertThat(gets("hit")).isEqualTo(1);
    }

    @Test
    @DisplayName("past expire-after-write the value is loaded again")
    void expiresAfterWrite() {
        lookup.get("p1", this::load);
        clock.advance(Duration.ofMinutes(5).plusSeconds(1));

        assertThat(lookup.get("p1", this::load)).contains("p1#2");
        assertThat(loads).hasValue(2);
    }

    @Test
    @DisplayName("a transient failure within serve-stale-for answers the old value, counted")
    void staleServedWithinWindowWhenRemoteFails() {
        lookup.get("p1", this::load);
        clock.advance(Duration.ofMinutes(10));

        assertThat(lookup.get("p1", failing(new ResourceAccessException("connection refused")))).contains("p1#1");
        assertThat(loads).hasValue(2);
        assertThat(staleServed()).isEqualTo(1);
    }

    static Stream<RuntimeException> transientFailures() {
        return Stream.of(
                new ResourceAccessException("connection refused"),
                HttpServerErrorException.create(HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable", HttpHeaders.EMPTY,
                        new byte[0], StandardCharsets.UTF_8),
                CallNotPermittedException.createCallNotPermittedException(CircuitBreaker.ofDefaults(NAME)),
                new IllegalStateException("call failed", new TimeoutException("no answer")),
                new IllegalStateException("wrapped", new ResourceAccessException("connection reset")));
    }

    @ParameterizedTest
    @MethodSource("transientFailures")
    @DisplayName("every transient failure, anywhere in the cause chain, may serve a stale value")
    void everyTransientFailureServesStale(RuntimeException failure) {
        lookup.get("p1", this::load);
        clock.advance(Duration.ofMinutes(10));

        assertThat(lookup.get("p1", failing(failure))).contains("p1#1");
        assertThat(staleServed()).isEqualTo(1);
    }

    @Test
    @DisplayName("past serve-stale-for the failure is rethrown")
    void failsAfterTheStaleWindow() {
        lookup.get("p1", this::load);
        clock.advance(Duration.ofHours(1).plusMinutes(5).plusSeconds(1));
        ResourceAccessException failure = new ResourceAccessException("connection refused");

        assertThatThrownBy(() -> lookup.get("p1", failing(failure))).isSameAs(failure);
        assertThat(staleServed()).isZero();
    }

    @Test
    @DisplayName("an empty result is answered and not cached")
    void emptyIsNotCached() {
        Function<String, Optional<String>> nothing = key -> {
            loads.incrementAndGet();
            return Optional.empty();
        };

        assertThat(lookup.get("p1", nothing)).isEmpty();
        assertThat(lookup.get("p1", nothing)).isEmpty();
        assertThat(loads).hasValue(2);
    }

    @Test
    @DisplayName("a 404 is rethrown and not cached")
    void errorsAreNotCached() {
        HttpClientErrorException failure = notFound();

        assertThatThrownBy(() -> lookup.get("p1", failing(failure))).isSameAs(failure)
                .isInstanceOf(HttpClientErrorException.NotFound.class);
        assertThat(lookup.get("p1", this::load)).contains("p1#2");
        assertThat(loads).hasValue(2);
    }

    @Test
    @DisplayName("a stale entry and a 404: rethrown, never the stale value")
    void nonTransientErrorNeverServesStale() {
        lookup.get("p1", this::load);
        clock.advance(Duration.ofMinutes(10));
        HttpClientErrorException failure = notFound();

        assertThatThrownBy(() -> lookup.get("p1", failing(failure))).isSameAs(failure);
        assertThat(staleServed()).isZero();
    }

    @Test
    @DisplayName("a 404 forgets the value from before: a later outage is not covered by it")
    void notFoundForgetsTheOldValue() {
        lookup.get("p1", this::load);
        clock.advance(Duration.ofMinutes(10));
        assertThatThrownBy(() -> lookup.get("p1", failing(notFound()))).isInstanceOf(HttpClientErrorException.NotFound.class);
        ResourceAccessException outage = new ResourceAccessException("connection refused");

        assertThatThrownBy(() -> lookup.get("p1", failing(outage))).isSameAs(outage);
        assertThat(staleServed()).isZero();
    }

    @Test
    @DisplayName("an empty result forgets the value from before: a later outage is not covered by it")
    void emptyForgetsTheOldValue() {
        lookup.get("p1", this::load);
        clock.advance(Duration.ofMinutes(10));
        assertThat(lookup.get("p1", key -> Optional.empty())).isEmpty();
        ResourceAccessException outage = new ResourceAccessException("connection refused");

        assertThatThrownBy(() -> lookup.get("p1", failing(outage))).isSameAs(outage);
        assertThat(staleServed()).isZero();
    }

    @Test
    @DisplayName("the cache holds at most max-size entries")
    void sizeIsBounded() {
        lookup.get("p1", this::load);
        lookup.get("p2", this::load);
        lookup.get("p3", this::load);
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

        @Test
        @DisplayName("the same key under alpha, then beta, loads twice; under alpha twice, once")
        void cacheKeyIsTenantScoped() {
            try (TenantContext.Scope alpha = TenantContext.open("alpha")) {
                assertThat(lookup.get("p1", CachedLookupTest.this::load)).contains("p1#1");
                assertThat(lookup.get("p1", CachedLookupTest.this::load)).contains("p1#1");
            }
            try (TenantContext.Scope beta = TenantContext.open("beta")) {
                assertThat(lookup.get("p1", CachedLookupTest.this::load)).contains("p1#2");
            }

            assertThat(loads).hasValue(2);
        }

        /** A verified token naming {@code tenant} (none when null), as the request's security context holds it. */
        private void authenticateAs(String tenant) {
            Jwt.Builder jwt = Jwt.withTokenValue("token").header("alg", "RS256").subject("user-a");
            if (tenant != null) {
                jwt.claim(TenantJwtAuthenticationToken.TENANT_CLAIM, tenant);
            }
            SecurityContextHolder.getContext().setAuthentication(
                    new TenantJwtAuthenticationToken(new JwtAuthenticationToken(jwt.build(), List.of())));
        }

        @Test
        @DisplayName("with no tenant bound (a platform route, another thread), the key is the caller's tenant: alpha's entry is never beta's")
        void noTenantContextScopesByTheCallersTenant() {
            // Three keys (alpha, beta, none) must all stay: with max-size 2 Caffeine may evict
            // alpha's entry in the background, and the last read would load again.
            CachedLookup<String, String> roomy = new CachedLookups(new MockEnvironment()
                    .withProperty("elioo.cache.device-hub.max-size", "10")
                    .withProperty("elioo.cache.device-hub.expire-after-write", "5m")
                    .withProperty("elioo.cache.device-hub.serve-stale-for", "1h"), clock, new SimpleMeterRegistry())
                    .create(NAME);
            try {
                authenticateAs("alpha");
                assertThat(roomy.get("p1", CachedLookupTest.this::load)).contains("p1#1");
                assertThat(roomy.get("p1", CachedLookupTest.this::load)).contains("p1#1");
                authenticateAs("beta");
                assertThat(roomy.get("p1", CachedLookupTest.this::load)).contains("p1#2");
                authenticateAs(null);
                assertThat(roomy.get("p1", CachedLookupTest.this::load)).contains("p1#3");
                try (TenantContext.Scope alpha = TenantContext.open("alpha")) {
                    assertThat(roomy.get("p1", CachedLookupTest.this::load)).contains("p1#1");
                }
            } finally {
                SecurityContextHolder.clearContext();
            }

            assertThat(loads).hasValue(3);
        }

        @Test
        @DisplayName("with no tenant the key is shared as before, and never answered to a tenant")
        void noTenantKeepsTodaysCache() {
            assertThat(lookup.get("p1", CachedLookupTest.this::load)).contains("p1#1");
            assertThat(lookup.get("p1", CachedLookupTest.this::load)).contains("p1#1");
            try (TenantContext.Scope alpha = TenantContext.open("alpha")) {
                assertThat(lookup.get("p1", CachedLookupTest.this::load)).contains("p1#2");
            }

            assertThat(loads).hasValue(2);
        }
    }
}

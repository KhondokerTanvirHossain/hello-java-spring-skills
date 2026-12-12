package com.elioo.appointment.core.cache;

import java.time.Clock;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.security.CallerContextFilter;
import com.elioo.appointment.core.security.TenantContext;
import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.stats.ConcurrentStatsCounter;
import com.github.benmanes.caffeine.cache.stats.StatsCounter;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.cache.CaffeineCacheMetrics;
import reactor.core.publisher.Mono;

/**
 * An in-process cache in front of one outbound call (GUIDE §9, Caching and read models, accepted:
 * P45). It lives inside the outbound adapter, around the circuit-breaker call; the port and the
 * application layer never know it exists. Made by {@link ReactiveCachedLookups#create(String)}.
 *
 * <ul>
 *   <li>An entry younger than {@code expire-after-write} is answered without a call (a hit).</li>
 *   <li>Otherwise the call is made (a miss). A value is stored; an empty {@code Mono} is answered
 *       and not stored, and forgets the entry from before.</li>
 *   <li>A transient failure ({@link TransientErrors}) with an entry younger than
 *       {@code expire-after-write + serve-stale-for} answers that entry's value and counts it in
 *       {@code cache.stale.served}. Any other failure is passed on and forgets the entry: a 404 is
 *       the remote's answer, so the value from before it is never served again.</li>
 *   <li>An entry is the tenant's that loaded it ({@link TenantContext}, from the subscriber's
 *       context, P51): another tenant, or a call with no tenant, never gets it. With no tenant bound
 *       (a platform route) the tenant is the request's caller's ({@link CallerContextFilter} records
 *       it in the Reactor context), since the loader usually relays that caller's token to another
 *       service's tenant route. Only a call with neither shares one key, as without tenancy.</li>
 * </ul>
 *
 * <p>Nothing blocks: Caffeine's {@link AsyncCache} holds completed futures, read with
 * {@code Mono.fromFuture}. Metrics, tagged {@code cache=<name>}: Micrometer's Caffeine binder
 * ({@code cache.gets} by {@code result}, {@code cache.size}, {@code cache.evictions}, …) and
 * {@code cache.stale.served}.
 */
public final class ReactiveCachedLookup<K, V> {

    private final CacheSettings settings;
    private final Clock clock;
    private final StatsCounter stats = new ConcurrentStatsCounter();
    private final AsyncCache<ScopedKey<K>, CacheEntry<V>> cache;
    private final Counter staleServed;

    ReactiveCachedLookup(CacheSettings settings, Clock clock, MeterRegistry meterRegistry) {
        this.settings = settings;
        this.clock = clock;
        this.cache = settings.caffeine(clock, stats).buildAsync();
        CaffeineCacheMetrics.monitor(meterRegistry, cache, settings.name());
        this.staleServed = Counter.builder("cache.stale.served")
                .description("Stale values answered because the remote failed transiently")
                .tag("cache", settings.name())
                .register(meterRegistry);
    }

    /**
     * The cached value for {@code key}, or {@code load}'s result. Nothing happens until subscribed.
     *
     * @param load the outbound call; an empty {@code Mono} means "nothing there", which is never cached
     */
    public Mono<V> get(K key, Function<? super K, Mono<V>> load) {
        return tenant().flatMap(tenant -> {
            ScopedKey<K> scoped = new ScopedKey<>(tenant.orElse(null), key);
            // asMap().get records no stats: the hit or miss is counted here, by freshness.
            CompletableFuture<CacheEntry<V>> present = cache.asMap().get(scoped);
            if (present == null) {
                stats.recordMisses(1);
                return load(scoped, load, null, null);
            }
            // Only completed futures are stored; true: a cancelled get never cancels the cached one.
            return Mono.fromFuture(present, true).flatMap(entry -> {
                if (settings.isFresh(entry, clock.instant())) {
                    stats.recordHits(1);
                    return Mono.just(entry.value());
                }
                stats.recordMisses(1);
                return load(scoped, load, present, entry);
            });
        });
    }

    /** The bound tenant; with none, the recorded caller's; empty when neither names one. */
    private static Mono<Optional<String>> tenant() {
        return TenantContext.current().flatMap(bound -> bound.isPresent() ? Mono.just(bound)
                : Mono.deferContextual(context -> Mono.just(context.<Caller>getOrEmpty(CallerContextFilter.CALLER_ATTRIBUTE)
                        .map(Caller::tenantId))));
    }

    private Mono<V> load(ScopedKey<K> scoped, Function<? super K, Mono<V>> load,
            CompletableFuture<CacheEntry<V>> present, CacheEntry<V> entry) {
        return Mono.defer(() -> load.apply(scoped.key()))
                .doOnNext(value -> cache.put(scoped, CompletableFuture.completedFuture(new CacheEntry<>(value, clock.instant()))))
                .switchIfEmpty(Mono.fromRunnable(() -> forget(scoped, present)))
                .onErrorResume(failure -> {
                    boolean transientFailure = TransientErrors.isTransient(failure);
                    if (entry != null && transientFailure && settings.mayServeStale(entry, clock.instant())) {
                        staleServed.increment();
                        return Mono.just(entry.value());
                    }
                    if (!transientFailure) {
                        forget(scoped, present);
                    }
                    return Mono.error(failure);
                });
    }

    private void forget(ScopedKey<K> scoped, CompletableFuture<CacheEntry<V>> present) {
        if (present != null) {
            cache.asMap().remove(scoped, present);
        }
    }

    /** The cache's own key: the caller's key within the tenant it was loaded for ({@code null}: none). */
    private record ScopedKey<K>(String tenantId, K key) { }

    /** Runs Caffeine's pending maintenance (eviction) now: tests. */
    void cleanUp() {
        cache.synchronous().cleanUp();
    }
}

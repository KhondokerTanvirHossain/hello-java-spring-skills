package com.elioo.appointment.core.cache;

import java.time.Clock;
import java.util.Optional;
import java.util.function.Function;

import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.security.CallerArgumentResolver;
import com.elioo.appointment.core.security.TenantContext;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.stats.ConcurrentStatsCounter;
import com.github.benmanes.caffeine.cache.stats.StatsCounter;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.cache.CaffeineCacheMetrics;

/**
 * An in-process cache in front of one outbound call (GUIDE §9, Caching and read models, accepted:
 * P45). It lives inside the outbound adapter, around the circuit-breaker call; the port and the
 * application layer never know it exists. Made by {@link CachedLookups#create(String)}.
 *
 * <ul>
 *   <li>An entry younger than {@code expire-after-write} is answered without a call (a hit).</li>
 *   <li>Otherwise the call is made (a miss). A present result is stored; an empty one is answered
 *       and not stored, and forgets the entry from before.</li>
 *   <li>A transient failure ({@link TransientErrors}) with an entry younger than
 *       {@code expire-after-write + serve-stale-for} answers that entry's value and counts it in
 *       {@code cache.stale.served}. Any other failure is rethrown and forgets the entry: a 404 is the
 *       remote's answer, so the value from before it is never served again.</li>
 *   <li>An entry is the tenant's that loaded it ({@link TenantContext}, P51): another tenant, or a
 *       call with no tenant, never gets it. With no tenant bound (a platform route, another thread)
 *       the tenant is the caller's ({@link CallerArgumentResolver#currentOrNull()}, from the verified
 *       token), since the loader usually relays that caller's token to another service's tenant
 *       route. Only a call with neither shares one key, as without tenancy.</li>
 * </ul>
 *
 * <p>Metrics, tagged {@code cache=<name>}: Micrometer's Caffeine binder ({@code cache.gets} by
 * {@code result}, {@code cache.size}, {@code cache.evictions}, …) and {@code cache.stale.served}.
 */
public final class CachedLookup<K, V> {

    private final CacheSettings settings;
    private final Clock clock;
    private final StatsCounter stats = new ConcurrentStatsCounter();
    private final Cache<ScopedKey<K>, CacheEntry<V>> cache;
    private final Counter staleServed;

    CachedLookup(CacheSettings settings, Clock clock, MeterRegistry meterRegistry) {
        this.settings = settings;
        this.clock = clock;
        this.cache = settings.caffeine(clock, stats).build();
        CaffeineCacheMetrics.monitor(meterRegistry, cache, settings.name());
        this.staleServed = Counter.builder("cache.stale.served")
                .description("Stale values answered because the remote failed transiently")
                .tag("cache", settings.name())
                .register(meterRegistry);
    }

    /**
     * The cached value for {@code key}, or {@code load}'s result.
     *
     * @param load the outbound call; empty means "nothing there", which is never cached
     */
    public Optional<V> get(K key, Function<? super K, Optional<V>> load) {
        ScopedKey<K> scoped = new ScopedKey<>(TenantContext.current().orElseGet(CachedLookup::callerTenant), key);
        // asMap().get records no stats: the hit or miss is counted here, by freshness.
        CacheEntry<V> entry = cache.asMap().get(scoped);
        if (entry != null && settings.isFresh(entry, clock.instant())) {
            stats.recordHits(1);
            return Optional.of(entry.value());
        }
        stats.recordMisses(1);
        Optional<V> loaded;
        try {
            loaded = load.apply(key);
        } catch (RuntimeException failure) {
            if (entry != null && TransientErrors.isTransient(failure) && settings.mayServeStale(entry, clock.instant())) {
                staleServed.increment();
                return Optional.of(entry.value());
            }
            if (entry != null && !TransientErrors.isTransient(failure)) {
                cache.asMap().remove(scoped, entry);
            }
            throw failure;
        }
        if (loaded.isPresent()) {
            cache.put(scoped, new CacheEntry<>(loaded.get(), clock.instant()));
        } else if (entry != null) {
            cache.asMap().remove(scoped, entry);
        }
        return loaded;
    }

    /** The tenant of the caller on this thread; {@code null} for none, or a caller with no tenant. */
    private static String callerTenant() {
        Caller caller = CallerArgumentResolver.currentOrNull();
        return caller == null ? null : caller.tenantId();
    }

    /** The cache's own key: the caller's key within the tenant it was loaded for ({@code null}: none). */
    private record ScopedKey<K>(String tenantId, K key) { }

    /** Runs Caffeine's pending maintenance (eviction) now: tests. */
    void cleanUp() {
        cache.cleanUp();
    }
}

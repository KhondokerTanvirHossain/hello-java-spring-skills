package {{root}}.core.cache;

import java.time.Clock;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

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
    private final AsyncCache<K, CacheEntry<V>> cache;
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
        return Mono.defer(() -> {
            // asMap().get records no stats: the hit or miss is counted here, by freshness.
            CompletableFuture<CacheEntry<V>> present = cache.asMap().get(key);
            if (present == null) {
                stats.recordMisses(1);
                return load(key, load, null, null);
            }
            // Only completed futures are stored; true: a cancelled get never cancels the cached one.
            return Mono.fromFuture(present, true).flatMap(entry -> {
                if (settings.isFresh(entry, clock.instant())) {
                    stats.recordHits(1);
                    return Mono.just(entry.value());
                }
                stats.recordMisses(1);
                return load(key, load, present, entry);
            });
        });
    }

    private Mono<V> load(K key, Function<? super K, Mono<V>> load, CompletableFuture<CacheEntry<V>> present,
            CacheEntry<V> entry) {
        return Mono.defer(() -> load.apply(key))
                .doOnNext(value -> cache.put(key, CompletableFuture.completedFuture(new CacheEntry<>(value, clock.instant()))))
                .switchIfEmpty(Mono.fromRunnable(() -> forget(key, present)))
                .onErrorResume(failure -> {
                    boolean transientFailure = TransientErrors.isTransient(failure);
                    if (entry != null && transientFailure && settings.mayServeStale(entry, clock.instant())) {
                        staleServed.increment();
                        return Mono.just(entry.value());
                    }
                    if (!transientFailure) {
                        forget(key, present);
                    }
                    return Mono.error(failure);
                });
    }

    private void forget(K key, CompletableFuture<CacheEntry<V>> present) {
        if (present != null) {
            cache.asMap().remove(key, present);
        }
    }

    /** Runs Caffeine's pending maintenance (eviction) now: tests. */
    void cleanUp() {
        cache.synchronous().cleanUp();
    }
}

package com.elioo.appointment.core.cache;

import java.time.Clock;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Makes the cached clients (GUIDE §9, Caching and read models, accepted: P45). An outbound adapter
 * takes this in its constructor and calls {@link #create(String)} once, so a cache without
 * {@code elioo.cache.<name>.max-size} or {@code .expire-after-write} refuses the service's start,
 * naming the property, as a pool without its size does.
 */
@Component
public class ReactiveCachedLookups {

    private final Environment environment;
    private final Clock clock;
    private final MeterRegistry meterRegistry;
    private final Set<String> names = ConcurrentHashMap.newKeySet();

    public ReactiveCachedLookups(Environment environment, Clock clock, MeterRegistry meterRegistry) {
        this.environment = environment;
        this.clock = clock;
        this.meterRegistry = meterRegistry;
    }

    /**
     * A new cache read from {@code elioo.cache.<name>.*}.
     *
     * @param name kebab-case, the remote's name ({@code device-hub}); one cache per name, since the
     *             name is its properties' segment and its metrics' tag
     */
    public <K, V> ReactiveCachedLookup<K, V> create(String name) {
        CacheSettings settings = CacheSettings.from(environment, name);
        if (!names.add(name)) {
            throw new IllegalStateException("Cache already created: " + name + " (GUIDE §9: one cache per name)");
        }
        return new ReactiveCachedLookup<>(settings, clock, meterRegistry);
    }
}

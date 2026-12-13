package com.elioo.appointment.core.cache;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.regex.Pattern;

import org.springframework.boot.convert.DurationStyle;
import org.springframework.core.env.Environment;
import org.springframework.util.StringUtils;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.stats.StatsCounter;

/**
 * One cache's settings, read from {@code elioo.cache.<name>.*} (GUIDE §9, Caching and read models,
 * accepted: P45). Every cache declares its size and expiry: {@code max-size} and
 * {@code expire-after-write} have no default, and the service refuses to start without them, as it
 * does without a pool size. {@code serve-stale-for} is how long after expiry a value may still
 * answer a transient failure of the remote.
 *
 * @param name             kebab-case; the properties' segment and the metrics' {@code cache} tag
 * @param maxSize          the most entries the cache holds
 * @param expireAfterWrite how long a value is fresh
 * @param serveStaleFor    how long after that it may answer a transient failure
 */
public record CacheSettings(String name, long maxSize, Duration expireAfterWrite, Duration serveStaleFor) {

    public static final Duration DEFAULT_SERVE_STALE_FOR = Duration.ofHours(1);

    private static final Pattern NAME = Pattern.compile("[a-z0-9-]+");

    /**
     * Reads {@code elioo.cache.<name>.max-size} and {@code .expire-after-write} (both required: a
     * missing or blank one is {@code IllegalStateException "Cache setting missing: elioo.cache.<name>.<property>
     * (GUIDE §9: every cache declares its size and expiry)"}) and {@code .serve-stale-for} (default 1 h).
     * A value present but malformed ({@code 10k}, {@code 5 minutes}), a size below 1, an expiry
     * not above zero or a negative stale window is {@code "Cache setting invalid: …"}, naming the
     * property, never its value.
     */
    public static CacheSettings from(Environment environment, String name) {
        if (name == null || !NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("Cache name is not kebab-case ([a-z0-9-]+): " + name);
        }
        long maxSize = maxSize(environment, name);
        Duration expireAfterWrite = duration(name, "expire-after-write", required(environment, name, "expire-after-write"));
        if (expireAfterWrite.isZero()) {
            throw invalid(name, "expire-after-write");
        }
        String serveStaleFor = environment.getProperty(prefix(name) + "serve-stale-for");
        return new CacheSettings(name, maxSize, expireAfterWrite, StringUtils.hasText(serveStaleFor)
                ? duration(name, "serve-stale-for", serveStaleFor)
                : DEFAULT_SERVE_STALE_FOR);
    }

    /**
     * The Caffeine builder both stacks' lookups start from: at most {@code max-size} entries, each
     * kept for {@code expire-after-write + serve-stale-for} on the given clock's time, its gets
     * counted by {@code stats} (a hit is a fresh entry, never a stale one kept for a failure).
     */
    Caffeine<Object, Object> caffeine(Clock clock, StatsCounter stats) {
        return Caffeine.newBuilder()
                .maximumSize(maxSize)
                .expireAfterWrite(expireAfterWrite.plus(serveStaleFor))
                .ticker(() -> {
                    Instant now = clock.instant();
                    return now.getEpochSecond() * 1_000_000_000L + now.getNano();
                })
                .recordStats(() -> stats);
    }

    /** Younger than {@code expire-after-write}: answered without a call. */
    boolean isFresh(CacheEntry<?> entry, Instant now) {
        return now.isBefore(entry.writtenAt().plus(expireAfterWrite));
    }

    /** Younger than {@code expire-after-write + serve-stale-for}: may answer a transient failure. */
    boolean mayServeStale(CacheEntry<?> entry, Instant now) {
        return now.isBefore(entry.writtenAt().plus(expireAfterWrite).plus(serveStaleFor));
    }

    private static String prefix(String name) {
        return "elioo.cache." + name + ".";
    }

    private static long maxSize(Environment environment, String name) {
        long maxSize;
        try {
            maxSize = Long.parseLong(required(environment, name, "max-size").strip());
        } catch (NumberFormatException e) {
            throw invalid(name, "max-size");
        }
        if (maxSize < 1) {
            throw invalid(name, "max-size");
        }
        return maxSize;
    }

    /** A duration in Spring's forms ({@code 5m}, {@code PT5M}, {@code 300000}), never negative. */
    private static Duration duration(String name, String property, String value) {
        Duration duration;
        try {
            duration = DurationStyle.detectAndParse(value.strip());
        } catch (IllegalArgumentException e) {
            throw invalid(name, property);
        }
        if (duration.isNegative()) {
            throw invalid(name, property);
        }
        return duration;
    }

    private static IllegalStateException invalid(String name, String property) {
        return new IllegalStateException("Cache setting invalid: " + prefix(name) + property
                + " (GUIDE §9: every cache declares its size and expiry)");
    }

    /** Blank is missing too: an empty environment variable must not leave a cache unbounded. */
    private static String required(Environment environment, String name, String property) {
        String value = environment.getProperty(prefix(name) + property);
        if (!StringUtils.hasText(value)) {
            throw new IllegalStateException("Cache setting missing: " + prefix(name) + property
                    + " (GUIDE §9: every cache declares its size and expiry)");
        }
        return value;
    }
}

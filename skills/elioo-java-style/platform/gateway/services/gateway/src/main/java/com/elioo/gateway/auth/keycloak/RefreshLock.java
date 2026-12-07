package com.elioo.gateway.auth.keycloak;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import reactor.core.publisher.Mono;

/**
 * One session's refresh lock across every replica (spec §5.4): the key
 * {@code elioo:gateway:refresh:<session id>} in the sessions' Redis, holding a value only its holder
 * knows, and expiring by itself after {@code expiry} (5 s), so a replica that dies holding it stops no one
 * for longer. Every call is a non-blocking Redis command; the wait polls on a timer, never on a Netty
 * thread, and is bounded.
 */
public final class RefreshLock {

    /** How often a waiter looks whether the lock is gone. */
    static final Duration POLL = Duration.ofMillis(50);

    private static final String PREFIX = "elioo:gateway:refresh:";

    /** Deletes the key only while it still holds the caller's value: a holder whose lock expired never frees another's. */
    private static final RedisScript<Long> COMPARE_AND_DELETE = RedisScript.of(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final ReactiveStringRedisTemplate redis;
    private final Duration expiry;

    /** {@code expiry}: 5 s, longer than a refresh's whole budget (token endpoint and Redis). */
    public RefreshLock(ReactiveStringRedisTemplate redis, Duration expiry) {
        this.redis = redis;
        this.expiry = expiry;
    }

    /** {@code SET <key> <random> NX PX <expiry>}: the holder's value when taken, empty when someone holds it. */
    public Mono<Optional<String>> tryAcquire(String sessionId) {
        String owner = UUID.randomUUID().toString();
        return redis.opsForValue().setIfAbsent(key(sessionId), owner, expiry)
                .map(taken -> Boolean.TRUE.equals(taken) ? Optional.of(owner) : Optional.<String>empty())
                .defaultIfEmpty(Optional.empty());
    }

    /** Frees the lock if {@code owner} still holds it (a compare-and-delete in one Lua call). */
    public Mono<Void> release(String sessionId, String owner) {
        return redis.execute(COMPARE_AND_DELETE, List.of(key(sessionId)), List.of(owner)).then();
    }

    /**
     * Completes once no one holds the lock, looking every 50 ms; fails with {@link StillHeldException}
     * when it is still held after {@code max}. Each look is one Redis command, itself bounded by the
     * command timeout.
     */
    public Mono<Void> awaitRelease(String sessionId, Duration max) {
        String key = key(sessionId);
        return Mono.defer(() -> {
            long deadline = System.nanoTime() + max.toNanos();
            return redis.hasKey(key)
                    .flatMap(held -> {
                        if (!Boolean.TRUE.equals(held)) {
                            return Mono.just(Boolean.TRUE);
                        }
                        return System.nanoTime() - deadline >= 0
                                ? Mono.error(new StillHeldException())
                                : Mono.<Boolean>empty();
                    })
                    .repeatWhenEmpty(looks -> looks.delayElements(POLL))
                    .then();
        });
    }

    static String key(String sessionId) {
        return PREFIX + sessionId;
    }

    /** The lock was still held when the wait ended. */
    public static final class StillHeldException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        StillHeldException() {
            super("refresh lock still held", null, false, false);
        }
    }
}

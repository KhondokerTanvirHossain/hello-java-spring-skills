package com.elioo.gateway.integration.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;

import com.elioo.gateway.auth.keycloak.RefreshLock;
import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;

import reactor.test.StepVerifier;

/** The refresh lock on a real Redis: one holder, its own value, its own expiry, a bounded wait. */
class RefreshLockIntegrationTest extends AbstractGatewayIntegrationTest {

    private static final String KEYS = "elioo:gateway:refresh:";

    @Autowired
    private ReactiveStringRedisTemplate redis;

    private RefreshLock lock() {
        return new RefreshLock(redis, Duration.ofSeconds(5));
    }

    private static String session() {
        return UUID.randomUUID().toString();
    }

    @Test
    void oneHolderAtATimeWithItsOwnValueAndAFiveSecondExpiry() {
        RefreshLock lock = lock();
        String session = session();

        Optional<String> first = lock.tryAcquire(session).block();
        Optional<String> second = lock.tryAcquire(session).block();

        assertThat(first).isPresent();
        assertThat(second).isEmpty();
        assertThat(redis.opsForValue().get(KEYS + session).block()).isEqualTo(first.get());
        Long ttl = redis.getExpire(KEYS + session).block().toMillis();
        assertThat(ttl).isBetween(4000L, 5000L);
        assertThat(lock.tryAcquire(session()).block()).as("another session's lock is its own").isPresent();
    }

    @Test
    void releaseFreesOnlyTheHoldersLock() {
        RefreshLock lock = lock();
        String session = session();
        String owner = lock.tryAcquire(session).block().orElseThrow();

        lock.release(session, "someone-else").block();
        assertThat(redis.hasKey(KEYS + session).block()).as("a stranger's release frees nothing").isTrue();

        lock.release(session, owner).block();
        assertThat(redis.hasKey(KEYS + session).block()).isFalse();
        assertThat(lock.tryAcquire(session).block()).isPresent();
    }

    /** A holder whose lock expired and was taken by another must not free the other's. */
    @Test
    void anExpiredHolderNeverFreesTheNextHoldersLock() {
        RefreshLock lock = lock();
        String session = session();
        redis.opsForValue().set(KEYS + session, "next-holder", Duration.ofSeconds(5)).block();

        lock.release(session, "expired-holder").block();

        assertThat(redis.opsForValue().get(KEYS + session).block()).isEqualTo("next-holder");
    }

    @Test
    void awaitReleaseEndsSoonAfterTheLockIsFreed() {
        RefreshLock lock = lock();
        String session = session();
        String owner = lock.tryAcquire(session).block().orElseThrow();

        StepVerifier.create(lock.awaitRelease(session, Duration.ofSeconds(5)))
                .then(() -> lock.release(session, owner).subscribe())
                .expectComplete()
                .verify(Duration.ofSeconds(2));
    }

    @Test
    void awaitReleaseOnAFreeLockEndsAtOnce() {
        StepVerifier.create(lock().awaitRelease(session(), Duration.ofSeconds(5)))
                .expectComplete()
                .verify(Duration.ofMillis(500));
    }

    @Test
    void awaitReleaseGivesUpAfterItsMaximum() {
        RefreshLock lock = lock();
        String session = session();
        lock.tryAcquire(session).block();

        long started = System.nanoTime();
        StepVerifier.create(lock.awaitRelease(session, Duration.ofMillis(300)))
                .expectError(RefreshLock.StillHeldException.class)
                .verify(Duration.ofSeconds(2));
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isBetween(Duration.ofMillis(300), Duration.ofMillis(1000));
    }
}

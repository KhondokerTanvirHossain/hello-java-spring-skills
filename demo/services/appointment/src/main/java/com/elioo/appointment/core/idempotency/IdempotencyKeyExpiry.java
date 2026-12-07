package com.elioo.appointment.core.idempotency;

import java.time.Duration;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.SmartLifecycle;

import com.elioo.appointment.core.util.exception.ErrorCodes;

import lombok.extern.slf4j.Slf4j;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/**
 * Deletes expired Idempotency-Keys every {@code elioo.idempotency.cleanup-interval} (P44), through
 * {@link IdempotencyStore#purgeExpired()}. Started with the application context; the first run is
 * one interval after the start. A tick that comes while a run is still going is dropped.
 *
 * <p>Its own scheduler: one single daemon thread ({@value #THREAD_NAME}) for the ticks, never an
 * event loop, and nothing blocks. Stopped and disposed with the context; a daemon thread never
 * holds the JVM open. A failed run is logged and the next interval tries again.
 */
@Slf4j
public final class IdempotencyKeyExpiry implements SmartLifecycle, DisposableBean {

    /** The expiry's thread, as thread dumps and logs show it. */
    public static final String THREAD_NAME = "elioo-idempotency-expiry";

    private final IdempotencyStore store;
    private final Duration interval;
    private final Scheduler scheduler;
    private Disposable ticks;

    public IdempotencyKeyExpiry(IdempotencyStore store, Duration interval) {
        this.store = store;
        this.interval = interval;
        this.scheduler = Schedulers.newSingle(THREAD_NAME, true);
    }

    @Override
    public synchronized void start() {
        if (ticks != null) {
            return;
        }
        ticks = Flux.interval(interval, scheduler)
                .onBackpressureDrop()
                .concatMap(tick -> purgeOnce(), 0)
                .subscribe();
    }

    @Override
    public synchronized void stop() {
        if (ticks == null) {
            return;
        }
        ticks.dispose();
        ticks = null;
    }

    @Override
    public synchronized boolean isRunning() {
        return ticks != null;
    }

    @Override
    public void destroy() {
        stop();
        scheduler.dispose();
    }

    /**
     * One run; completes empty, never with an error: an error would end the ticks without a word,
     * and keys would pile up for good.
     */
    Mono<Void> purgeOnce() {
        return store.purgeExpired()
                .doOnNext(deleted -> log.debug("Expired Idempotency-Keys deleted: {}", deleted))
                .doOnError(e -> log.warn("Deleting expired Idempotency-Keys failed: {}; the next run tries again",
                        ErrorCodes.of(e), e))
                .onErrorComplete()
                .then();
    }
}

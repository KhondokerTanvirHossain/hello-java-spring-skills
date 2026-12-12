package com.elioo.appointment.core.idempotency;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.springframework.context.SmartLifecycle;

import com.elioo.appointment.core.util.exception.ErrorCodes;

import lombok.extern.slf4j.Slf4j;

/**
 * Deletes expired Idempotency-Keys every {@code elioo.idempotency.cleanup-interval} (P44), through
 * {@link IdempotencyStore#purgeExpired()}. Started with the application context; the first run is
 * one interval after the start, the next one interval after the last ended.
 *
 * <p>Its own thread: one virtual-thread scheduled executor ({@value #THREAD_NAME}), never a request
 * thread; stopped with the context. A failed run is logged and the next interval tries again.
 */
@Slf4j
public final class IdempotencyKeyExpiry implements SmartLifecycle {

    /** The expiry's thread, as thread dumps and logs show it. */
    public static final String THREAD_NAME = "elioo-idempotency-expiry";

    /** How long a stop waits for a running purge to end. */
    private static final Duration STOP_WAIT = Duration.ofSeconds(5);

    private final IdempotencyStore store;
    private final Duration interval;
    private ScheduledExecutorService scheduler;

    public IdempotencyKeyExpiry(IdempotencyStore store, Duration interval) {
        this.store = store;
        this.interval = interval;
    }

    @Override
    public synchronized void start() {
        if (scheduler != null) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name(THREAD_NAME).factory());
        scheduler.scheduleWithFixedDelay(this::purgeOnce, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    public synchronized void stop() {
        if (scheduler == null) {
            return;
        }
        scheduler.shutdownNow();
        try {
            scheduler.awaitTermination(STOP_WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        scheduler = null;
    }

    @Override
    public synchronized boolean isRunning() {
        return scheduler != null;
    }

    /**
     * One run. Never throws, not even an {@link Error}: anything thrown would end the schedule without
     * a word, and keys would pile up for good.
     */
    void purgeOnce() {
        try {
            int deleted = store.purgeExpired();
            log.debug("Expired Idempotency-Keys deleted: {}", deleted);
        } catch (Throwable e) {
            log.warn("Deleting expired Idempotency-Keys failed: {}; the next run tries again", ErrorCodes.of(e), e);
        }
    }
}

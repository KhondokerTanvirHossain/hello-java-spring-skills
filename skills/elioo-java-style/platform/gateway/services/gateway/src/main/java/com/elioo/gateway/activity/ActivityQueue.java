package com.elioo.gateway.activity;

import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * The bounded hand-off between the request threads and the one sender thread. {@link #offer} never blocks
 * and never waits for Kafka: a full queue drops the record and counts it ({@code activity.dropped}).
 */
public final class ActivityQueue {

    private final BlockingQueue<ActivityRecord> queue;
    private final MeterRegistry meters;

    public ActivityQueue(int capacity, MeterRegistry meters) {
        this.queue = new ArrayBlockingQueue<>(capacity);
        this.meters = meters;
    }

    public boolean offer(ActivityRecord record) {
        boolean queued = queue.offer(record);
        if (!queued) {
            meters.counter("activity.dropped", "reason", "queue_full").increment();
        }
        return queued;
    }

    /** The next record, or null once {@code wait} has passed with none. */
    public ActivityRecord poll(Duration wait) throws InterruptedException {
        return queue.poll(wait.toNanos(), TimeUnit.NANOSECONDS);
    }
}

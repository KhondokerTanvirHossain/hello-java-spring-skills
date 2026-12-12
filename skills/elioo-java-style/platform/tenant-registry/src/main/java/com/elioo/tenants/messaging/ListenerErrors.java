package com.elioo.tenants.messaging;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.springframework.kafka.listener.ContainerPausingBackOffHandler;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.ErrorHandlingUtils;
import org.springframework.kafka.listener.ListenerContainerPauseService;
import org.springframework.kafka.listener.RetryListener;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.ExponentialBackOff;
import org.springframework.util.backoff.FixedBackOff;

import com.elioo.tenants.core.messaging.TransientFailures;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * What a failure of the registry's listeners ({@link MigrationReportListener}, {@link CommandResultListener}) leads to.
 * Spring Kafka's default would try a record ten times with no pause and then skip it for good, so a database failover
 * would drop the reports and results that arrive during it. The two cases the listeners handle themselves (a value that
 * is no record, a tenant the registry does not know) never reach this handler.
 *
 * <ul>
 *   <li>The database unavailable ({@link TransientFailures}: a failover, a restart, a pool that found no connection
 *       within its 3 s): the record is tried again in place, the listener's partitions paused between attempts (the
 *       consumer keeps polling, so {@code max.poll.interval.ms} never ends its membership). The pauses start at
 *       {@code elioo.tenant-registry.listener-retry.first-pause} (1 s) and double up to
 *       {@code .longest-pause} (60 s). <b>Budget: no limit.</b> A failover or a restart of the database takes from
 *       seconds to a few minutes, and an outage of any length is outlasted. A skipped record is lost for good: a
 *       {@code failed} report would leave an active tenant on a broken schema, and a result would leave a step
 *       waiting until it fails after hours. A record that waits delays only the records behind it on its partition, and
 *       nothing can be stored while the database is away anyway. One WARN when a record starts waiting.</li>
 *   <li>Anything else (a bug, a constraint the record breaks): 3 attempts 1 s apart, then the record is logged at
 *       ERROR with its topic, partition, offset and key (never the value), counted in {@code registry.listener.skipped}
 *       (tag {@code topic}), and the partition moves on. The registry has no dead-letter topic: its Kafka user may
 *       write only {@code platform.tenant.v1} and {@code platform.tenant-command.v1}, so the log line's offset is how an
 *       operator finds the record.</li>
 * </ul>
 * The kind is decided again when a record's failure changes kind: a record that failed on an outage and then, the
 * database back, fails on a constraint is skipped after its 3 attempts; one that failed as poison and then on an outage
 * waits for the database, and is never skipped while it is away.
 */
@Slf4j
public final class ListenerErrors {

    static final String SKIPPED = "registry.listener.skipped";

    private static final long POISON_INTERVAL_MILLIS = 1_000;
    /** 2 retries: 3 attempts in all. */
    private static final long POISON_RETRIES = 2;
    private static final double PAUSE_MULTIPLIER = 2;

    private ListenerErrors() {
    }

    /**
     * The listeners' error handler.
     *
     * @param pauses       pauses a listener's partitions between attempts and resumes them
     * @param meters       where {@code registry.listener.skipped} goes
     * @param firstPause   the first pause after an attempt that met an unavailable database
     * @param longestPause the longest pause between two such attempts
     */
    public static DefaultErrorHandler handler(ListenerContainerPauseService pauses, MeterRegistry meters, Duration firstPause,
            Duration longestPause) {
        Objects.requireNonNull(pauses, "pauses");
        Objects.requireNonNull(meters, "meters");
        if (firstPause.isNegative() || firstPause.isZero() || longestPause.compareTo(firstPause) < 0) {
            throw new IllegalArgumentException("The listener retry pauses must be positive, the longest no shorter than the first: "
                    + firstPause + ", " + longestPause);
        }
        BackOff poison = new FixedBackOff(POISON_INTERVAL_MILLIS, POISON_RETRIES);
        ExponentialBackOff outage = new ExponentialBackOff(firstPause.toMillis(), PAUSE_MULTIPLIER);
        outage.setMaxInterval(longestPause.toMillis());
        DefaultErrorHandler handler = new DefaultErrorHandler((record, exception) -> skip(record, exception, meters), poison,
                new ContainerPausingBackOffHandler(pauses));
        handler.setBackOffFunction((record, failure) -> TransientFailures.isTransient(failure) ? outage : poison);
        handler.setRetryListeners(new Kinds(handler));
        return handler;
    }

    /** The end of a poison record: logged and counted, never a transient failure (that one is tried again). */
    private static void skip(ConsumerRecord<?, ?> record, Exception exception, MeterRegistry meters) {
        Exception failure = failureOf(exception);
        if (TransientFailures.isTransient(failure)) {
            throw new IllegalStateException("The database was unavailable at the record's last attempt: it is tried again,"
                    + " not skipped", failure);
        }
        log.error("Record skipped after its attempts failed: topic={} partition={} offset={} key={} error={}",
                record.topic(), record.partition(), record.offset(), record.key(), failure.getClass().getSimpleName(), failure);
        Counter.builder(SKIPPED).tag("topic", record.topic())
                .description("Records a registry listener could not store and skipped, by topic")
                .register(meters)
                .increment();
    }

    /** The listener's own exception, without the container's wrapper. */
    private static Exception failureOf(Exception exception) {
        Exception failure = ErrorHandlingUtils.findRootCause(exception);
        return failure == null ? exception : failure;
    }

    /**
     * Watches each failed attempt's kind. A record's first transient failure logs one WARN. When a record's failures
     * change kind, the handler's attempt state is cleared, so the next failure starts the back-off of its own kind.
     */
    private static final class Kinds implements RetryListener {

        private final DefaultErrorHandler handler;
        private final Map<TopicPartition, Attempt> last = new ConcurrentHashMap<>();

        Kinds(DefaultErrorHandler handler) {
            this.handler = handler;
        }

        /** The last failed attempt on a partition: its record's offset, and whether it was transient. */
        private record Attempt(long offset, boolean transientFailure) { }

        @Override
        public void failedDelivery(ConsumerRecord<?, ?> record, Exception exception, int deliveryAttempt) {
            boolean transientFailure = TransientFailures.isTransient(exception);
            Attempt previous = last.put(new TopicPartition(record.topic(), record.partition()),
                    new Attempt(record.offset(), transientFailure));
            boolean sameRecord = previous != null && previous.offset() == record.offset();
            if (sameRecord && previous.transientFailure() != transientFailure) {
                handler.clearThreadState();
            }
            if (transientFailure && !(sameRecord && previous.transientFailure())) {
                log.warn("Listener failed on an unavailable database; its partitions pause and the record is tried again"
                        + " until it is stored: topic={} partition={} offset={} key={} error={}", record.topic(),
                        record.partition(), record.offset(), record.key(), failureOf(exception).getClass().getSimpleName());
            }
        }
    }
}

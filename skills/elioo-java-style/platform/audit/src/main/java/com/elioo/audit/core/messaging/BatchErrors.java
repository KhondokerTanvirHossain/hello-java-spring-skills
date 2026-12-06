package com.elioo.audit.core.messaging;

import java.util.Objects;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.RetryListener;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * What a batch listener's failure leads to (GUIDE §17). {@link ListenerErrors} decides per record; a
 * batch listener fails as a whole, and Spring's batch handling ignores the per-failure back-off, so a
 * batch gets the one rule the activity ingest needs: the whole batch is retried in place, from 1 s
 * doubling to at most 60 s, without limit, whatever the failure. The consumer is kept alive between
 * attempts (Spring's batch retry polls it paused), the offsets are not committed, and nothing behind the
 * batch overtakes it. A record stored by a failed attempt is stored again: duplicates are tolerated.
 *
 * <p>Counts {@code elioo.messaging.retries} with the same tag as {@link ListenerErrors} (one per
 * retry); one WARN when a batch first fails, with topic, partition, offsets and the error code or
 * class, never a value.
 */
@Slf4j
public final class BatchErrors {

    private BatchErrors() {
    }

    /**
     * @param quarantine the recoverer's destination: unreachable while the back-off has no limit, kept so a
     *                   limit added later cannot drop a record
     * @param registry   where the meters go
     */
    public static DefaultErrorHandler errorHandler(Quarantine quarantine, MeterRegistry registry) {
        Objects.requireNonNull(quarantine, "quarantine");
        Objects.requireNonNull(registry, "registry");
        DefaultErrorHandler handler = new DefaultErrorHandler(new QuarantineRecoverer(quarantine, registry),
                ListenerErrors.outage());
        handler.setRetryListeners(new Retries(registry));
        return handler;
    }

    private static final class Retries implements RetryListener {

        private final Counter transientRetries;
        private final Counter poisonRetries;

        Retries(MeterRegistry registry) {
            this.transientRetries = counter(registry, "transient");
            this.poisonRetries = counter(registry, "poison");
        }

        private static Counter counter(MeterRegistry registry, String kind) {
            return Counter.builder(ListenerErrors.RETRIES).tag("kind", kind)
                    .description("Failed listener attempts retried, by kind of failure")
                    .register(registry);
        }

        @Override
        public void failedDelivery(ConsumerRecord<?, ?> record, Exception exception, int deliveryAttempt) {
            // Batch listeners are delivered as ConsumerRecords; a single record is counted the same way.
            (TransientFailures.isTransient(exception) ? transientRetries : poisonRetries).increment();
        }

        @Override
        public void failedDelivery(ConsumerRecords<?, ?> records, Exception exception, int deliveryAttempt) {
            boolean transientFailure = TransientFailures.isTransient(exception);
            (transientFailure ? transientRetries : poisonRetries).increment();
            if (deliveryAttempt == 1) {
                Exception failure = ListenerErrors.failureOf(exception);
                ConsumerRecord<?, ?> first = records.iterator().hasNext() ? records.iterator().next() : null;
                log.warn("Batch listener failed; the whole batch is retried in place until it is applied:"
                                + " records={} topic={} partition={} firstOffset={} transient={} error={}",
                        records.count(), first == null ? null : first.topic(),
                        first == null ? null : first.partition(), first == null ? null : first.offset(),
                        transientFailure, ListenerErrors.errorOf(failure), ListenerErrors.stackTraceOf(failure));
            }
        }
    }
}

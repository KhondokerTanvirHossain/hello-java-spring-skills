package com.elioo.audit.core.messaging;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.Collections;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.listener.BackOffHandler;
import org.springframework.kafka.listener.ContainerPausingBackOffHandler;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.ErrorHandlingUtils;
import org.springframework.kafka.listener.ListenerContainerPauseService;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.listener.RetryListener;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.ExponentialBackOff;
import org.springframework.util.backoff.FixedBackOff;

import com.elioo.audit.core.util.exception.ErrorCodes;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * What a listener's failure leads to (GUIDE §17; the messaging kit's rules, spec §5.4, with one change:
 * nothing audit is dead-lettered). The error handler retries a record in place, pausing its
 * listener's partitions between attempts instead of sleeping on the consumer thread:
 * <ul>
 *   <li>a database or other dependency that is unavailable ({@link TransientFailures}): back-off from
 *       1 s, doubling to at most 60 s, without limit, so the record is applied once the dependency
 *       is back and nothing behind it overtakes it;</li>
 *   <li>anything else is a poison record: 3 attempts 1 s apart, then {@link QuarantineRecoverer} stores
 *       the raw record in {@code audit_quarantine}, and the partition moves on.</li>
 * </ul>
 *
 * <p>The kind is decided per record, and again when the failure changes kind: a record that fails
 * on an outage and then, the database back, on a constraint is quarantined after its 3 attempts
 * rather than retried forever; one that fails as poison and then on an outage is retried in place,
 * never quarantined while the dependency is away.
 *
 * <p>Meters: {@code elioo.messaging.retries} (tag {@code kind}, {@code transient} or {@code poison},
 * one per retry) and {@code elioo.messaging.paused.partitions}, the partitions the error handler has
 * paused now; the recoverer counts {@code elioo.audit.quarantined}. Log lines name topic, partition,
 * offset, key (its length and hash) and event id (capped, control characters replaced), never the value: one WARN when a record starts waiting on an outage. A line
 * carries the failure's stack trace (D17), except for a constraint violation, whose driver text quotes
 * the row: that line names the constraint instead (P17).
 */
@Slf4j
public final class ListenerErrors {

    static final String RETRIES = "elioo.messaging.retries";
    static final String PAUSED_PARTITIONS = "elioo.messaging.paused.partitions";

    private static final long FIRST_PAUSE_MILLIS = 1_000;
    private static final double PAUSE_MULTIPLIER = 2;
    private static final long LONGEST_PAUSE_MILLIS = 60_000;
    private static final long POISON_INTERVAL_MILLIS = 1_000;
    /** 2 retries: 3 attempts in all. */
    private static final long POISON_RETRIES = 2;

    /** The SHA-256 bytes a key is shown by: 12 hex digits, enough to tell keys apart in a log. */
    private static final int KEY_HASH_BYTES = 6;
    /** The longest {@code ce_id} a log line shows: a UUID is 36. */
    private static final int EVENT_ID_MAX = 128;
    /** Control characters and line or paragraph separators: anything that could end a log line. */
    private static final Pattern CONTROL = Pattern.compile("[\\p{Cc}\\p{Zl}\\p{Zp}]");

    private ListenerErrors() {
    }

    /**
     * The listeners' error handler: {@code DefaultErrorHandler(recoverer, poison back-off,
     * pausing back-off handler)} whose back-off function gives a transient failure the unbounded
     * one.
     *
     * @param quarantine where a poison record is stored once its attempts are used up
     * @param pauses     pauses a listener's partitions between attempts and resumes them
     * @param registry   where the meters go
     */
    public static DefaultErrorHandler errorHandler(Quarantine quarantine, ListenerContainerPauseService pauses,
            MeterRegistry registry) {
        Objects.requireNonNull(quarantine, "quarantine");
        Objects.requireNonNull(pauses, "pauses");
        Objects.requireNonNull(registry, "registry");
        BackOff poison = new FixedBackOff(POISON_INTERVAL_MILLIS, POISON_RETRIES);
        BackOff outage = outage();
        Pausing pausing = new Pausing(new ContainerPausingBackOffHandler(pauses), registry);
        DefaultErrorHandler handler = new DefaultErrorHandler(new QuarantineRecoverer(quarantine, registry),
                poison, pausing);
        handler.setBackOffFunction((record, failure) -> TransientFailures.isTransient(failure) ? outage : poison);
        handler.setRetryListeners(new Kinds(handler));
        return handler;
    }

    /** From 1 s, doubling, at most 60 s, never STOP (no attempt or time limit). */
    static BackOff outage() {
        ExponentialBackOff backOff = new ExponentialBackOff(FIRST_PAUSE_MILLIS, PAUSE_MULTIPLIER);
        backOff.setMaxInterval(LONGEST_PAUSE_MILLIS);
        return backOff;
    }

    /** The listener's own exception, without the container's wrapper. */
    static Exception failureOf(Exception exception) {
        Exception failure = ErrorHandlingUtils.findRootCause(exception);
        return failure == null ? exception : failure;
    }

    /**
     * The failure as a log line names it: its error code or class, and for a constraint violation
     * the constraint's name (P17).
     */
    static String errorOf(Exception failure) {
        return quotesTheRow(failure) ? ErrorCodes.of(failure) + " constraint=" + ErrorCodes.constraintName(failure)
                : ErrorCodes.of(failure);
    }

    /**
     * The exception to log with a line (D17), or null for a constraint violation, whose message quotes
     * the row's values ({@code Failing row contains (...)}, {@code Key (column)=(value)}): SLF4J
     * drops a null last argument that has no placeholder.
     */
    static Exception stackTraceOf(Exception failure) {
        return quotesTheRow(failure) ? null : failure;
    }

    private static boolean quotesTheRow(Throwable failure) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = failure; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof DataIntegrityViolationException) {
                return true;
            }
        }
        return false;
    }

    /**
     * The key as a log line shows it: its length and the first 12 hex digits of its SHA-256, never its bytes.
     * A key is whatever a producer sent: shown raw it could forge log lines or fill them, and the hash still
     * finds the record in the quarantine, which keeps the key itself.
     */
    static String keyOf(ConsumerRecord<?, ?> record) {
        if (record.key() == null) {
            return "null";
        }
        byte[] key = record.key() instanceof byte[] raw ? raw
                : String.valueOf(record.key()).getBytes(StandardCharsets.UTF_8);
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(key);
            return key.length + " bytes sha256:" + HexFormat.of().formatHex(hash, 0, KEY_HASH_BYTES);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing from this JVM", e);
        }
    }

    /**
     * The {@code ce_id} header as a log line shows it: at most {@value #EVENT_ID_MAX} characters, every
     * control character replaced by {@code ?}, so a forged header cannot start a log line of its own.
     */
    static String eventIdOf(ConsumerRecord<?, ?> record) {
        Header header = record.headers().lastHeader(CloudEventHeaders.ID);
        if (header == null || header.value() == null) {
            return null;
        }
        String id = new String(header.value(), StandardCharsets.UTF_8);
        if (id.length() > EVENT_ID_MAX) {
            // Never half a surrogate pair at the cut.
            int end = Character.isHighSurrogate(id.charAt(EVENT_ID_MAX - 1)) ? EVENT_ID_MAX - 1 : EVENT_ID_MAX;
            id = id.substring(0, end);
        }
        return CONTROL.matcher(id).replaceAll("?");
    }

    /**
     * Pauses the listener's partitions for each back-off (Spring's container-pausing handler), counts
     * the retry by kind, and remembers the containers it paused for the paused-partitions gauge.
     */
    private static final class Pausing implements BackOffHandler {

        private final BackOffHandler pausing;
        private final Set<MessageListenerContainer> containers = ConcurrentHashMap.newKeySet();
        private final Counter transientRetries;
        private final Counter poisonRetries;

        Pausing(BackOffHandler pausing, MeterRegistry registry) {
            this.pausing = pausing;
            this.transientRetries = retries(registry, "transient");
            this.poisonRetries = retries(registry, "poison");
            Gauge.builder(PAUSED_PARTITIONS, this, Pausing::pausedPartitions)
                    .description("Partitions a listener's error handler has paused between attempts")
                    .register(registry);
        }

        private static Counter retries(MeterRegistry registry, String kind) {
            return Counter.builder(RETRIES).tag("kind", kind)
                    .description("Failed listener attempts retried, by kind of failure")
                    .register(registry);
        }

        @Override
        public void onNextBackOff(MessageListenerContainer container, Exception exception, long nextBackOff) {
            (TransientFailures.isTransient(exception) ? transientRetries : poisonRetries).increment();
            if (container != null) {
                containers.add(container);
            }
            pausing.onNextBackOff(container, exception, nextBackOff);
        }

        @Override
        public void onNextBackOff(MessageListenerContainer container, TopicPartition partition, long nextBackOff) {
            if (container != null) {
                containers.add(container);
            }
            pausing.onNextBackOff(container, partition, nextBackOff);
        }

        /** Every assigned partition of a paused container, and the partitions paused on their own. */
        private double pausedPartitions() {
            int paused = 0;
            for (MessageListenerContainer container : containers) {
                Collection<TopicPartition> assigned = container.getAssignedPartitions();
                if (assigned == null) {
                    continue;
                }
                paused += container.isPauseRequested() ? assigned.size()
                        : (int) assigned.stream().filter(container::isPartitionPauseRequested).count();
            }
            return paused;
        }
    }

    /**
     * Watches each failed attempt's kind. A record's first transient failure logs one WARN. When a
     * record's failures change kind, the handler's attempt state is cleared, so the next failure
     * starts the back-off of its own kind: Spring starts over only when the exception's class
     * changes, and an {@code AppException} is one class for an outage and a conflict alike.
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
                Exception failure = failureOf(exception);
                log.warn("Listener failed on an unavailable dependency; its partitions pause and the record is"
                                + " retried in place until it is applied: topic={} partition={} offset={} key={}"
                                + " eventId={} error={}",
                        record.topic(), record.partition(), record.offset(), keyOf(record), eventIdOf(record),
                        errorOf(failure), stackTraceOf(failure));
            }
        }
    }
}

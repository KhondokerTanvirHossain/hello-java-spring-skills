package com.elioo.appointment.core.messaging;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.BackOffHandler;
import org.springframework.kafka.listener.ContainerPausingBackOffHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.ErrorHandlingUtils;
import org.springframework.kafka.listener.ListenerContainerPauseService;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.listener.RetryListener;
import org.springframework.kafka.support.SendResult;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.ExponentialBackOff;
import org.springframework.util.backoff.FixedBackOff;

import com.elioo.appointment.core.util.exception.ErrorCodes;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * What a listener's failure leads to (spec §5.4). The error handler retries a record in place,
 * pausing its listener's partitions between attempts instead of sleeping on the consumer thread:
 * <ul>
 *   <li>a database or other dependency that is unavailable ({@link TransientFailures}): back-off from
 *       1 s, doubling to at most 60 s, without limit, so the record is applied once the dependency
 *       is back and nothing behind it overtakes it;</li>
 *   <li>anything else is a poison record: 3 attempts 1 s apart, then the dead-letter topic
 *       {@code <consumer-service>.dlt.<source-topic>}, on the record's partition number, and the
 *       partition moves on;</li>
 *   <li>a record without a tenant, or for a tenant that is removed, in a service with tenancy
 *       ({@link MissingTenantException} and its subclasses, P51) goes to the dead-letter topic at its
 *       first attempt: no attempt could ever place it.</li>
 * </ul>
 * A dead letter keeps the record's key, value and headers, and carries the error's class
 * ({@code kafka_dlt-exception-fqcn}) and the original topic, partition and offset, never the
 * exception's message or stack trace: a message can quote the data.
 *
 * <p>The kind is decided per record, and again when the failure changes kind: a record that fails
 * on an outage and then, the database back, on a constraint is dead-lettered after its 3 attempts
 * rather than retried forever; one that fails as poison and then on an outage is retried in place,
 * never dead-lettered while the dependency is away.
 *
 * <p>Meters (spec §5.5): {@code elioo.messaging.dead.letters} (tag {@code topic}, the source topic),
 * {@code elioo.messaging.retries} (tag {@code kind}, {@code transient} or {@code poison}, one per
 * retry), and {@code elioo.messaging.paused.partitions}, the partitions the error handler has paused
 * now. Log lines name topic, partition, offset, key and event id, never the value: one WARN when a
 * record starts waiting on an outage, one ERROR per dead letter. A line carries the failure's stack
 * trace (D17), except for a constraint violation, whose driver text quotes the row: that line names
 * the constraint instead (P17). A dead letter whose send fails is logged twice: this class's line
 * with the record's ids, and Spring's, with the send's stack trace.
 *
 * <p>Accepted limitation (P50): an outage pauses the partition only once it surfaces as an error. A
 * database that refuses or resets connections does at once. One that stops answering without
 * either (a hung host, a partition) surfaces on the reactive stack within the pool's acquire time,
 * since the pool checks every connection it hands out (GUIDE §9), but on the servlet stack Hikari
 * skips that check for a connection used in the last 500 ms, and JDBC has no socket timeout, so the
 * listener can wait on it. On both stacks a statement already running when the database stops
 * answering waits with no bound, until Kafka's {@code max.poll.interval.ms} ends the consumer's
 * membership and the partition is assigned again; the upsert is idempotent, so the record is applied
 * once either way.
 */
@Slf4j
public final class DeadLetters {

    static final String DEAD_LETTERS = "elioo.messaging.dead.letters";
    static final String RETRIES = "elioo.messaging.retries";
    static final String PAUSED_PARTITIONS = "elioo.messaging.paused.partitions";

    private static final long FIRST_PAUSE_MILLIS = 1_000;
    private static final double PAUSE_MULTIPLIER = 2;
    private static final long LONGEST_PAUSE_MILLIS = 60_000;
    private static final long POISON_INTERVAL_MILLIS = 1_000;
    /** 2 retries: 3 attempts in all. */
    private static final long POISON_RETRIES = 2;
    /** A topic name that is valid, so a consumer name is checked when the handler is made. */
    private static final String ANY_TOPIC = "any.any.v1";

    private DeadLetters() {
    }

    /**
     * The listeners' error handler: {@code DefaultErrorHandler(recoverer, poison back-off,
     * pausing back-off handler)} whose back-off function gives a transient failure the unbounded
     * one.
     *
     * @param template        sends the dead letters
     * @param consumerService the consuming service ({@code spring.application.name}), the dead-letter
     *                        topics' prefix
     * @param pauses          pauses a listener's partitions between attempts and resumes them
     * @param registry        where the meters go
     * @throws IllegalArgumentException the consumer service is not a valid topic name part
     */
    public static DefaultErrorHandler errorHandler(KafkaOperations<String, String> template, String consumerService,
            ListenerContainerPauseService pauses, MeterRegistry registry) {
        Objects.requireNonNull(template, "template");
        Objects.requireNonNull(pauses, "pauses");
        Objects.requireNonNull(registry, "registry");
        TopicName.deadLetter(consumerService, ANY_TOPIC);
        BackOff poison = new FixedBackOff(POISON_INTERVAL_MILLIS, POISON_RETRIES);
        BackOff outage = outage();
        Pausing pausing = new Pausing(new ContainerPausingBackOffHandler(pauses), registry);
        DefaultErrorHandler handler = new DefaultErrorHandler(new Recoverer(template, consumerService, registry),
                poison, pausing);
        handler.setBackOffFunction((record, failure) -> TransientFailures.isTransient(failure) ? outage : poison);
        handler.addNotRetryableExceptions(MissingTenantException.class);
        handler.setRetryListeners(new Kinds(handler));
        return handler;
    }

    /** From 1 s, doubling, at most 60 s, never STOP (no attempt or time limit). */
    private static BackOff outage() {
        ExponentialBackOff backOff = new ExponentialBackOff(FIRST_PAUSE_MILLIS, PAUSE_MULTIPLIER);
        backOff.setMaxInterval(LONGEST_PAUSE_MILLIS);
        return backOff;
    }

    /** The listener's own exception, without the container's wrapper. */
    private static Exception failureOf(Exception exception) {
        Exception failure = ErrorHandlingUtils.findRootCause(exception);
        return failure == null ? exception : failure;
    }

    /**
     * The failure as a log line names it: its error code or class, and for a constraint violation
     * the constraint's name (P17).
     */
    private static String errorOf(Exception failure) {
        return quotesTheRow(failure) ? ErrorCodes.of(failure) + " constraint=" + ErrorCodes.constraintName(failure)
                : ErrorCodes.of(failure);
    }

    /**
     * The exception to log with a line (D17), or null for a constraint violation, whose message quotes
     * the row's values ({@code Failing row contains (...)}, {@code Key (column)=(value)}): SLF4J
     * drops a null last argument that has no placeholder.
     */
    private static Exception stackTraceOf(Exception failure) {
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

    private static String eventIdOf(ConsumerRecord<?, ?> record) {
        Header header = record.headers().lastHeader(CloudEventHeaders.ID);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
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
                        record.topic(), record.partition(), record.offset(), record.key(), eventIdOf(record),
                        errorOf(failure), stackTraceOf(failure));
            }
        }
    }

    /**
     * Spring's dead-letter recoverer, to {@code <consumer>.dlt.<source>} on the record's partition,
     * without the exception-message and stack-trace headers (value and key alike). It names the
     * listener's own exception in the error-class header, never Spring's wrapper, refuses to
     * dead-letter a transient failure, and logs its own lines: the failed send of a dead letter
     * included, which no producer listener logs.
     */
    private static final class Recoverer extends DeadLetterPublishingRecoverer {

        private final String consumerService;
        private final MeterRegistry registry;

        Recoverer(KafkaOperations<String, String> template, String consumerService, MeterRegistry registry) {
            super(template, (record, failure) -> new TopicPartition(
                    TopicName.deadLetter(consumerService, record.topic()), record.partition()));
            // EX_MSG and EX_STACKTRACE cover the key's message and stack-trace headers too.
            excludeHeader(HeaderNames.HeadersToAdd.EX_MSG, HeaderNames.HeadersToAdd.EX_STACKTRACE);
            this.consumerService = consumerService;
            this.registry = registry;
        }

        @Override
        public void accept(ConsumerRecord<?, ?> record, Consumer<?, ?> consumer, Exception exception) {
            Exception failure = failureOf(exception);
            if (TransientFailures.isTransient(failure)) {
                throw new IllegalStateException("A dependency was unavailable at the record's last attempt: it is"
                        + " retried in place, not dead-lettered", failure);
            }
            String deadLetterTopic = TopicName.deadLetter(consumerService, record.topic());
            try {
                super.accept(record, consumer, failure);
            } catch (RuntimeException publishFailed) {
                log.error("Dead-letter send failed; the record is tried again: topic={} partition={} offset={}"
                                + " key={} eventId={} error={} deadLetterTopic={} sendError={}",
                        record.topic(), record.partition(), record.offset(), record.key(), eventIdOf(record),
                        errorOf(failure), deadLetterTopic, OutboxSender.failureOf(publishFailed));
                throw publishFailed;
            }
            log.error("Record dead-lettered: topic={} partition={} offset={} key={} eventId={} error={}"
                            + " deadLetterTopic={}",
                    record.topic(), record.partition(), record.offset(), record.key(), eventIdOf(record),
                    errorOf(failure), deadLetterTopic, stackTraceOf(failure));
            Counter.builder(DEAD_LETTERS).tag("topic", record.topic())
                    .description("Records sent to a dead-letter topic, by source topic")
                    .register(registry)
                    .increment();
        }

        /**
         * Sends and waits for the result. A failure is logged by {@link #accept} with the record's ids,
         * and by Spring with the send's stack trace when the handler takes the record up again.
         */
        @Override
        protected void publish(ProducerRecord<Object, Object> outRecord, KafkaOperations<Object, Object> kafkaTemplate,
                ConsumerRecord<?, ?> inRecord) {
            CompletableFuture<SendResult<Object, Object>> sent;
            try {
                sent = kafkaTemplate.send(outRecord);
            } catch (RuntimeException e) {
                sent = CompletableFuture.failedFuture(e);
            }
            verifySendResult(kafkaTemplate, outRecord, sent, inRecord);
        }
    }
}

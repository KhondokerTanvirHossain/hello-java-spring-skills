package com.elioo.tenants.core.messaging;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.support.SendResult;

import com.elioo.tenants.core.util.exception.ErrorCodes;

/**
 * Sends one outbox row to Kafka (P50, spec §5.3, §5.5): the row's key and value, its CloudEvents
 * ({@code ce_*}), {@code content-type} and {@code tenant-id} headers, and a null value for a tombstone.
 * The registry's own copy of the kit's sender: the one change is the {@code tenant-id} header, which the registry's
 * {@code platform.tenant.v1} records carry (kit-files.txt does not list it, so the drift check leaves it alone). The stored
 * {@code traceparent} and {@code baggage} are not copied: they are opened as the current context
 * around the send ({@link TraceContextCodec#openStored}), so the template's producer observation
 * takes the stored context as its parent and writes the producer span's own headers.
 */
public final class OutboxSender {

    private static final String CLOUD_EVENTS_PREFIX = "ce_";
    /** The tenant a record is about (contract, Kafka). The kit's sender sends the ce_* and content-type headers only. */
    private static final String TENANT_HEADER = "tenant-id";

    private final KafkaOperations<String, String> kafka;
    private final TraceContextCodec trace;

    public OutboxSender(KafkaOperations<String, String> kafka, TraceContextCodec trace) {
        this.kafka = Objects.requireNonNull(kafka, "kafka");
        this.trace = Objects.requireNonNull(trace, "trace");
    }

    /**
     * Sends one row, without waiting for its acknowledgement.
     *
     * @return completes with the acknowledgement, or exceptionally; a send Kafka refuses at once
     *         (no metadata within {@code max.block.ms}, a full buffer) returns an already failed
     *         future, never throws
     */
    public CompletableFuture<SendResult<String, String>> send(OutboxRow row) {
        ProducerRecord<String, String> record = new ProducerRecord<>(row.topic(), null, row.key(), row.payload(),
                headersOf(row.headers()));
        try (TraceContextCodec.Scope stored = trace.openStored(row.headers())) {
            return kafka.send(record);
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    /**
     * What a log line may name of a failed send (GUIDE §7): the error code or class of the
     * innermost cause, the one that says what went wrong ({@code TimeoutException}), not the
     * wrappers around it.
     */
    public static String failureOf(Throwable failure) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable innermost = failure;
        for (Throwable cause = failure; cause != null && seen.add(cause); cause = cause.getCause()) {
            innermost = cause;
        }
        return ErrorCodes.of(innermost);
    }

    private static RecordHeaders headersOf(Map<String, String> stored) {
        RecordHeaders headers = new RecordHeaders();
        stored.forEach((name, value) -> {
            if (name.startsWith(CLOUD_EVENTS_PREFIX) || CloudEventHeaders.CONTENT_TYPE.equals(name) || TENANT_HEADER.equals(name)) {
                headers.add(name, value.getBytes(StandardCharsets.UTF_8));
            }
        });
        return headers;
    }
}

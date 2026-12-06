package com.elioo.audit.adapter.in.messaging;

import java.util.List;
import java.util.Objects;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;

import com.elioo.audit.ingest.AuditRecordReader;
import com.elioo.audit.ingest.IncomingAuditEvent;
import com.elioo.audit.store.AuditEventStore;
import com.elioo.audit.store.AuditEventStore.Outcome;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * Consumes every {@code <service>.audit.v1} topic listed in {@code elioo.audit.topics} (GUIDE §17), one
 * record at a time, in partition order. A record's raw value is read by {@link AuditRecordReader} and
 * appended to the stream {@code <topic>:<partition>} by {@link AuditEventStore}; the offset is committed
 * once the listener returns (ack mode {@code record}), after the append's transaction committed.
 *
 * <p>No transaction here: each attempt's append is a transaction of its own, so a retry after a moved
 * stream head reads the new head instead of joining a transaction already marked rollback-only.
 * Failures go to the error handling of {@code core.messaging}: a database outage or a moved head is
 * retried in place without limit; anything else, an {@code InvalidAuditRecordException} included, is
 * tried 3 times and then put in {@code audit_quarantine}, and the partition moves on.
 *
 * <p>Counts {@code audit.ingest.stored} and {@code audit.ingest.duplicates}. Logs carry ids only.
 */
@Slf4j
public class AuditEventListener {

    static final String STORED = "audit.ingest.stored";
    static final String DUPLICATES = "audit.ingest.duplicates";

    private final List<String> topics;
    private final AuditRecordReader reader;
    private final AuditEventStore store;
    private final Counter stored;
    private final Counter duplicates;

    /**
     * @param topics the audit topics to consume, at least one
     */
    public AuditEventListener(List<String> topics, AuditRecordReader reader, AuditEventStore store,
            MeterRegistry registry) {
        this.topics = List.copyOf(topics);
        if (this.topics.isEmpty()) {
            throw new IllegalArgumentException("an audit listener needs at least one topic");
        }
        this.reader = Objects.requireNonNull(reader, "reader");
        this.store = Objects.requireNonNull(store, "store");
        this.stored = Counter.builder(STORED).description("Audit events stored").register(registry);
        this.duplicates = Counter.builder(DUPLICATES)
                .description("Audit events received again after they were stored, and not stored twice")
                .register(registry);
    }

    /** The topics this listener consumes, for its {@code @KafkaListener} expression. */
    public List<String> topics() {
        return topics;
    }

    // __listener is this bean: its topics are the ones elioo.audit.topics lists (AuditServiceProperties).
    @KafkaListener(topics = "#{__listener.topics()}", groupId = "audit")
    public void onRecord(ConsumerRecord<byte[], byte[]> record) {
        IncomingAuditEvent event = reader.read(record.value());
        String stream = record.topic() + ":" + record.partition();
        Outcome outcome = store.append(stream, event);
        if (outcome == Outcome.STORED) {
            stored.increment();
        } else {
            duplicates.increment();
        }
        log.debug("Audit event {}: stream={} offset={} auditId={} entityId={}", outcome, stream, record.offset(),
                event.auditId(), event.entityId());
    }
}

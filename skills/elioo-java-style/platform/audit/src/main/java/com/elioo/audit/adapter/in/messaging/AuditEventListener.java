package com.elioo.audit.adapter.in.messaging;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;

import com.elioo.audit.ingest.AuditRecordReader;
import com.elioo.audit.ingest.IncomingAuditEvent;
import com.elioo.audit.ingest.InvalidAuditRecordException;
import com.elioo.audit.store.AuditEventStore;
import com.elioo.audit.store.AuditEventStore.Outcome;
import com.elioo.audit.store.RemovedTenants;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * Consumes every {@code <service>.audit.v1} topic listed in {@code elioo.audit.topics} (GUIDE §17), one
 * record at a time, in partition order. A record's raw value is read by {@link AuditRecordReader} and
 * appended to the stream {@code <topic>:<partition>} by {@link AuditEventStore}, or {@code <slug>/<topic>:<partition>} when the
 * record carries a {@code tenant-id} header ({@link TenantHeader}); the offset is committed
 * once the listener returns (ack mode {@code record}), after the append's transaction committed. An event
 * whose {@code service} is not its topic's ({@code <service>.audit.v1}) is refused like any other invalid
 * record: a service's credentials write its own topic only, so the topic is what vouches for the service.
 *
 * <p>No transaction here: each attempt's append is a transaction of its own, so a retry after a moved
 * stream head reads the new head instead of joining a transaction already marked rollback-only.
 * Failures go to the error handling of {@code core.messaging}: a database outage or a moved head is
 * retried in place without limit; anything else, an {@code InvalidAuditRecordException} included, is
 * tried 3 times and then put in {@code audit_quarantine}, and the partition moves on.
 *
 * <p>A record of a tenant removed whole ({@link RemovedTenants}) is dropped, not stored and not quarantined: either
 * would hold the removed tenant's value again. Its {@code tenant-id} header is looked at before its value is read, so a
 * removed tenant's record that cannot be read is dropped too, never put in the quarantine; a record of no tenant is
 * read as before. Counts {@code audit.ingest.stored}, {@code audit.ingest.duplicates} and
 * {@code audit.removed-tenant.dropped}. Logs carry ids only.
 */
@Slf4j
public class AuditEventListener {

    static final String STORED = "audit.ingest.stored";
    static final String DUPLICATES = "audit.ingest.duplicates";
    static final String REMOVED_TENANT_DROPPED = "audit.removed-tenant.dropped";
    /** A service's audit topic is {@code <service>.audit.v1} (the kit's {@code elioo.audit.topic}). */
    private static final String TOPIC_SUFFIX = ".audit.v1";

    private final List<String> topics;
    private final AuditRecordReader reader;
    private final AuditEventStore store;
    private final Counter stored;
    private final Counter duplicates;
    private final Counter removedTenantDropped;
    private final RemovedTenants removedTenants;

    /**
     * @param topics the audit topics to consume, at least one
     */
    public AuditEventListener(List<String> topics, AuditRecordReader reader, AuditEventStore store,
            MeterRegistry registry) {
        this(topics, reader, store, registry, RemovedTenants.none());
    }

    /**
     * @param topics the audit topics to consume, at least one
     * @param removedTenants the tenants removed whole: a record of one is dropped
     */
    public AuditEventListener(List<String> topics, AuditRecordReader reader, AuditEventStore store,
            MeterRegistry registry, RemovedTenants removedTenants) {
        this.removedTenants = Objects.requireNonNull(removedTenants, "removedTenants");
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
        this.removedTenantDropped = Counter.builder(REMOVED_TENANT_DROPPED)
                .description("Records dropped because their tenant was removed whole")
                .register(registry);
    }

    /** The topics this listener consumes, for its {@code @KafkaListener} expression. */
    public List<String> topics() {
        return topics;
    }

    // __listener is this bean: its topics are the ones elioo.audit.topics lists (AuditServiceProperties).
    @KafkaListener(topics = "#{__listener.topics()}", groupId = "audit")
    public void onRecord(ConsumerRecord<byte[], byte[]> record) {
        // The tenant first: a removed tenant's record is dropped unread, so it never fails into the quarantine.
        Optional<String> tenant = TenantHeader.of(record);
        if (tenant.isPresent() && removedTenants.contains(tenant.get())) {
            dropped(record);
            return;
        }
        IncomingAuditEvent event = reader.read(record.value());
        if (!record.topic().equals(event.service() + TOPIC_SUFFIX)) {
            throw new InvalidAuditRecordException("service: not the service of the topic the event came on");
        }
        String stream = TenantHeader.stream(record.topic() + ":" + record.partition(), tenant);
        Outcome outcome = tenant.isPresent() ? store.append(stream, tenant.get(), event) : store.append(stream, event);
        if (outcome == Outcome.STORED) {
            stored.increment();
        } else if (outcome == Outcome.TENANT_REMOVED) {
            // Removed after the look above: the store looked again under the tenant's lock.
            dropped(record);
            return;
        } else {
            duplicates.increment();
        }
        log.debug("Audit event {}: stream={} offset={} auditId={} entityId={}", outcome, stream, record.offset(),
                event.auditId(), event.entityId());
    }

    private void dropped(ConsumerRecord<byte[], byte[]> record) {
        removedTenantDropped.increment();
        log.warn("Audit event dropped, its tenant was removed: topic={} partition={} offset={}", record.topic(),
                record.partition(), record.offset());
    }
}

package com.elioo.audit.adapter.in.messaging;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;

import com.elioo.audit.core.messaging.BatchListenerConfig;
import com.elioo.audit.ingest.ActivityRecord;
import com.elioo.audit.ingest.ActivityRecordReader;
import com.elioo.audit.ingest.InvalidActivityRecordException;
import com.elioo.audit.ingest.InvalidAuditRecordException;
import com.elioo.audit.store.ActivityStore;
import com.elioo.audit.store.RemovedTenants;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * Consumes the gateway's activity topic ({@code elioo.activity.topic}, GUIDE §17) a poll at a time:
 * every record the poll returned is read by {@link ActivityRecordReader} and the readable ones are
 * inserted as one batch by {@link ActivityStore}. The offsets are committed once the listener returns.
 *
 * <p>Lossy by design: a record that cannot be read (bad JSON, a missing field, a value past its bound)
 * is dropped and counted, never quarantined, and the rest of the batch is stored. A record's {@code tenant-id}
 * header ({@link TenantHeader}) is the row's {@code tenant_id}; a header that is not a slug makes the record unreadable. A database failure
 * is not caught here: the container's error handling ({@link com.elioo.audit.core.messaging.BatchErrors})
 * retries the whole batch in place without limit, whatever the failure, from 1 s doubling to at most 60 s
 * (a record stored by a failed attempt is stored again: duplicates are tolerated). Nothing behind the batch
 * overtakes it, so a batch that can never be stored stalls its partition: the alert on
 * {@code elioo.messaging.retries{kind=poison}} is what finds it.
 *
 * <p>A record of a tenant removed whole ({@link RemovedTenants}) is dropped like an unreadable one, and counted in
 * {@code audit.removed-tenant.dropped}. Counts {@code activity.stored}, {@code activity.sanitised} (a route that was not masked as sent)
 * and {@code activity.poison.dropped}, each after the batch is stored, so a retried batch counts once.
 * Logs carry topic, partition and offsets, never a value.
 */
@Slf4j
public class ActivityListener {

    static final String STORED = "activity.stored";
    static final String SANITISED = "activity.sanitised";
    static final String POISON_DROPPED = "activity.poison.dropped";
    static final String REMOVED_TENANT_DROPPED = "audit.removed-tenant.dropped";

    private final List<String> topics;
    private final ActivityRecordReader reader;
    private final ActivityStore store;
    private final Counter stored;
    private final Counter sanitised;
    private final Counter poisonDropped;
    private final Counter removedTenantDropped;
    private final RemovedTenants removedTenants;

    /**
     * @param topic the activity topic
     */
    public ActivityListener(String topic, ActivityRecordReader reader, ActivityStore store, MeterRegistry registry) {
        this(topic, reader, store, registry, RemovedTenants.none());
    }

    /**
     * @param topic the activity topic
     * @param removedTenants the tenants removed whole: a record of one is dropped
     */
    public ActivityListener(String topic, ActivityRecordReader reader, ActivityStore store, MeterRegistry registry,
            RemovedTenants removedTenants) {
        this.removedTenants = Objects.requireNonNull(removedTenants, "removedTenants");
        if (topic == null || topic.isBlank()) {
            throw new IllegalArgumentException("the activity listener needs a topic (elioo.activity.topic)");
        }
        this.topics = List.of(topic.strip());
        this.reader = Objects.requireNonNull(reader, "reader");
        this.store = Objects.requireNonNull(store, "store");
        this.stored = Counter.builder(STORED).description("Activity records stored").register(registry);
        this.sanitised = Counter.builder(SANITISED)
                .description("Activity records whose route was masked again here: the emitter sent it unmasked")
                .register(registry);
        this.poisonDropped = Counter.builder(POISON_DROPPED)
                .description("Activity records dropped because they could not be read")
                .register(registry);
        this.removedTenantDropped = Counter.builder(REMOVED_TENANT_DROPPED)
                .description("Records dropped because their tenant was removed whole")
                .register(registry);
    }

    /** The topics this listener consumes, for its {@code @KafkaListener} expression. */
    public List<String> topics() {
        return topics;
    }

    // __listener is this bean: its topics are the one elioo.activity.topic names.
    @KafkaListener(topics = "#{__listener.topics()}", groupId = "audit-activity",
            containerFactory = BatchListenerConfig.BATCH_CONTAINER_FACTORY)
    public void onBatch(List<ConsumerRecord<byte[], byte[]>> records) {
        List<ActivityRecord> readable = new ArrayList<>(records.size());
        List<String> tenants = new ArrayList<>(records.size());
        int routesSanitised = 0;
        int dropped = 0;
        Map<String, Boolean> removedInBatch = new HashMap<>();
        for (ConsumerRecord<byte[], byte[]> record : records) {
            try {
                ActivityRecordReader.Reading reading = reader.read(record.value());
                String tenant = TenantHeader.of(record).orElse(null);
                if (tenant != null && removedInBatch.computeIfAbsent(tenant, removedTenants::contains)) {
                    removedTenantDropped.increment();
                    log.warn("Activity record dropped, its tenant was removed: topic={} partition={} offset={}",
                            record.topic(), record.partition(), record.offset());
                    continue;
                }
                readable.add(reading.record());
                tenants.add(tenant);
                if (reading.routeSanitised()) {
                    routesSanitised++;
                }
            } catch (InvalidActivityRecordException | InvalidAuditRecordException e) {
                dropped++;
                log.debug("Activity record dropped: topic={} partition={} offset={}", record.topic(),
                        record.partition(), record.offset());
            }
        }
        int removed = store.insertAll(readable, tenants);
        if (removed > 0) {
            // Removed while the batch was read: the store looked again under the tenant's lock.
            removedTenantDropped.increment(removed);
            log.warn("Activity records dropped, their tenant was removed: count={} topic={} partition={}", removed,
                    records.get(0).topic(), records.get(0).partition());
        }
        stored.increment(readable.size() - removed);
        sanitised.increment(routesSanitised);
        if (dropped > 0) {
            poisonDropped.increment(dropped);
            ConsumerRecord<byte[], byte[]> first = records.get(0);
            log.warn("Activity records dropped as unreadable: count={} batch={} topic={} partition={} firstOffset={}",
                    dropped, records.size(), first.topic(), first.partition(), first.offset());
        }
    }
}

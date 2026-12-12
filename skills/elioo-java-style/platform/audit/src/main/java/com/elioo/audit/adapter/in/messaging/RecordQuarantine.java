package com.elioo.audit.adapter.in.messaging;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;

import com.elioo.audit.core.messaging.Quarantine;
import com.elioo.audit.ingest.InvalidAuditRecordException;
import com.elioo.audit.store.QuarantineStore;
import com.elioo.audit.store.QuarantinedRecord;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * The inbound messaging adapter's {@link Quarantine}: hands the consumer record, as the broker held it,
 * to {@link QuarantineStore} with the failure's class, never its message. The listeners consume raw
 * bytes ({@code ByteArrayDeserializer}), so the key and value reach the store untouched. A record whose
 * tenant was removed whole is not stored by the store; it is counted in {@code audit.removed-tenant.dropped}
 * instead, with a WARN line of ids only, and {@link #store} returns false so the recoverer neither logs nor
 * counts it as quarantined.
 */
@Slf4j
public class RecordQuarantine implements Quarantine {

    private final QuarantineStore store;
    private final Counter removedTenantDropped;

    public RecordQuarantine(QuarantineStore store, MeterRegistry registry) {
        this.store = Objects.requireNonNull(store, "store");
        this.removedTenantDropped = Counter.builder(AuditEventListener.REMOVED_TENANT_DROPPED)
                .description("Records dropped because their tenant was removed whole")
                .register(registry);
    }

    @Override
    public boolean store(ConsumerRecord<?, ?> record, Exception failure) {
        List<QuarantinedRecord.Header> headers = new ArrayList<>();
        for (Header header : record.headers()) {
            headers.add(new QuarantinedRecord.Header(header.key(), header.value()));
        }
        boolean stored = store.quarantine(new QuarantinedRecord(record.topic(), record.partition(), record.offset(),
                bytes(record.key()), bytes(record.value()), headers), failure.getClass(), tenantOf(record));
        if (!stored) {
            removedTenantDropped.increment();
            log.warn("Record dropped, not quarantined, its tenant was removed: topic={} partition={} offset={}",
                    record.topic(), record.partition(), record.offset());
        }
        return stored;
    }

    /** The record's tenant when its header is a valid one; an invalid header leaves the tenant unset. */
    private static String tenantOf(ConsumerRecord<?, ?> record) {
        try {
            return TenantHeader.of(record).orElse(null);
        } catch (InvalidAuditRecordException e) {
            return null;
        }
    }

    /** The raw bytes; a deserialized key or value (a listener on other deserializers) as its UTF-8 text. */
    private static byte[] bytes(Object content) {
        return switch (content) {
            case null -> null;
            case byte[] raw -> raw;
            default -> content.toString().getBytes(StandardCharsets.UTF_8);
        };
    }
}

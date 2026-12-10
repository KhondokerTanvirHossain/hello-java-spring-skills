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

/**
 * The inbound messaging adapter's {@link Quarantine}: hands the consumer record, as the broker held it,
 * to {@link QuarantineStore} with the failure's class, never its message. The listeners consume raw
 * bytes ({@code ByteArrayDeserializer}), so the key and value reach the store untouched.
 */
public class RecordQuarantine implements Quarantine {

    private final QuarantineStore store;

    public RecordQuarantine(QuarantineStore store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    @Override
    public void store(ConsumerRecord<?, ?> record, Exception failure) {
        List<QuarantinedRecord.Header> headers = new ArrayList<>();
        for (Header header : record.headers()) {
            headers.add(new QuarantinedRecord.Header(header.key(), header.value()));
        }
        store.quarantine(new QuarantinedRecord(record.topic(), record.partition(), record.offset(),
                bytes(record.key()), bytes(record.value()), headers), failure.getClass(), tenantOf(record));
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

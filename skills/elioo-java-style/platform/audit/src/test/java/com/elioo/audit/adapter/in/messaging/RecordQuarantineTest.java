package com.elioo.audit.adapter.in.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.audit.store.QuarantineStore;
import com.elioo.audit.store.QuarantinedRecord;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * The adapter tells the recoverer whether the record was stored: a record of a tenant removed whole is
 * refused by the store, counted as dropped here, and reported as not stored, so it is never counted as
 * quarantined.
 */
@DisplayName("RecordQuarantine")
class RecordQuarantineTest {

    private static final String TENANT = "alpha";

    private final QuarantineStore store = mock(QuarantineStore.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final RecordQuarantine quarantine = new RecordQuarantine(store, registry);

    private static ConsumerRecord<byte[], byte[]> tenantRecord() {
        ConsumerRecord<byte[], byte[]> record = new ConsumerRecord<>("appointment.audit.v1", 0, 7,
                "k".getBytes(StandardCharsets.UTF_8), "v".getBytes(StandardCharsets.UTF_8));
        record.headers().add(new RecordHeader(TenantHeader.NAME, TENANT.getBytes(StandardCharsets.UTF_8)));
        return record;
    }

    private double dropped() {
        return registry.get(AuditEventListener.REMOVED_TENANT_DROPPED).counter().count();
    }

    @Test
    @DisplayName("a stored record is reported as stored, and nothing is counted as dropped")
    void storedRecordIsReportedStored() {
        when(store.quarantine(any(QuarantinedRecord.class), any(), eq(TENANT))).thenReturn(true);

        boolean stored = quarantine.store(tenantRecord(), new IllegalArgumentException("bad json"));

        assertThat(stored).isTrue();
        assertThat(dropped()).isZero();
    }

    @Test
    @DisplayName("a record the store refuses (its tenant was removed) is reported as not stored and counted as dropped")
    void refusedRecordIsReportedNotStored() {
        when(store.quarantine(any(QuarantinedRecord.class), any(), eq(TENANT))).thenReturn(false);

        boolean stored = quarantine.store(tenantRecord(), new IllegalArgumentException("bad json"));

        assertThat(stored).isFalse();
        assertThat(dropped()).isEqualTo(1.0);
    }
}

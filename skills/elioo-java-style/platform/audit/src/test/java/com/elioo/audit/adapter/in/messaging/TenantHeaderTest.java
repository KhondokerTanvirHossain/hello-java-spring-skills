package com.elioo.audit.adapter.in.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.elioo.audit.core.messaging.TransientFailures;
import com.elioo.audit.ingest.InvalidAuditRecordException;

/** A record's tenant is its tenant-id header (T§5.7, R7): a slug, or no tenant at all. */
@DisplayName("TenantHeader")
class TenantHeaderTest {

    private static ConsumerRecord<byte[], byte[]> record(byte[]... tenantHeaders) {
        ConsumerRecord<byte[], byte[]> record = new ConsumerRecord<>("appointment.audit.v1", 0, 7, null, new byte[0]);
        for (byte[] value : tenantHeaders) {
            record.headers().add(new RecordHeader(TenantHeader.NAME, value));
        }
        return record;
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("a record without the header has no tenant and keeps today's stream")
    void absentHeaderKeepsTodaysStream() {
        Optional<String> tenant = TenantHeader.of(record());

        assertThat(tenant).isEmpty();
        assertThat(TenantHeader.stream("appointment.audit.v1:0", tenant)).isEqualTo("appointment.audit.v1:0");
    }

    @Test
    @DisplayName("a slug in the header is the tenant and prefixes the stream: <slug>/<topic>:<partition>")
    void slugPrefixesTheStream() {
        Optional<String> tenant = TenantHeader.of(record(utf8("acme-2")));

        assertThat(tenant).contains("acme-2");
        assertThat(TenantHeader.stream("appointment.audit.v1:0", tenant)).isEqualTo("acme-2/appointment.audit.v1:0");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "Acme", "a", "acme/x", "acme_x", "1acme", "acme corp", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "acme\n", "%"})
    @DisplayName("a value that is not a slug is an invalid record, never one a transient failure: it is quarantined")
    void badValueRefused(String value) {
        assertThatThrownBy(() -> TenantHeader.of(record(utf8(value))))
                .isInstanceOfSatisfying(InvalidAuditRecordException.class, refused -> {
                    assertThat(refused).hasMessage("tenant-id: not a tenant");
                    assertThat(TransientFailures.isTransient(refused)).isFalse();
                });
    }

    @Test
    @DisplayName("a header that is not UTF-8, has no value, or is repeated is refused")
    void unreadableOrRepeatedHeaderRefused() {
        assertThatThrownBy(() -> TenantHeader.of(record(new byte[] {'a', (byte) 0xC3, (byte) 0x28})))
                .isInstanceOf(InvalidAuditRecordException.class);
        assertThatThrownBy(() -> TenantHeader.of(record((byte[]) null))).isInstanceOf(InvalidAuditRecordException.class);
        assertThatThrownBy(() -> TenantHeader.of(record(utf8("acme"), utf8("beta"))))
                .isInstanceOf(InvalidAuditRecordException.class);
    }
}

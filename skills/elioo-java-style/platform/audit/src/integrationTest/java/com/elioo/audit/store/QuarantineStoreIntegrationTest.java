package com.elioo.audit.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import com.elioo.audit.AuditDatabase;
import com.elioo.audit.adapter.in.messaging.RecordQuarantine;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import tools.jackson.databind.json.JsonMapper;

/**
 * The quarantine path below the error handler: {@link RecordQuarantine} hands the consumer record to
 * {@link QuarantineStore}, which writes it as the runtime user (so its grants are what is exercised).
 */
@DisplayName("QuarantineStore")
class QuarantineStoreIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-06T10:15:30Z");

    private final QuarantineStore store = new QuarantineStore(JdbcClient.create(new DriverManagerDataSource(
            AuditDatabase.POSTGRES.getJdbcUrl(), AuditDatabase.RUNTIME, AuditDatabase.RUNTIME_PASSWORD)),
            JsonMapper.builder().build(), Clock.fixed(NOW, ZoneOffset.UTC));
    private final RecordQuarantine quarantine = new RecordQuarantine(store, new SimpleMeterRegistry());

    @AfterEach
    void clearAsOwner() throws SQLException {
        try (Connection owner = AuditDatabase.asOwner(); Statement statement = owner.createStatement()) {
            statement.executeUpdate("TRUNCATE audit.audit_quarantine");
        }
    }

    @Test
    @DisplayName("it stores the raw record as the runtime user: bytes, headers, source, error class and time, never the message")
    void storesTheRawRecordAsTheRuntimeUser() throws Exception {
        ConsumerRecord<byte[], byte[]> record = new ConsumerRecord<>("appointment.audit.v1", 2, 41L,
                utf8("Booking:1"), utf8("{not json"));
        record.headers().add(new RecordHeader("ce_id", utf8("abc")));

        quarantine.store(record, new IllegalStateException("the message may quote data: patient 7"));

        try (Connection owner = AuditDatabase.asOwner();
             PreparedStatement statement = owner.prepareStatement("""
                     SELECT topic, partition, record_offset, record_key, record_value, headers->>'ce_id',
                            error_class, quarantined_at, row_to_json(q)::text FROM audit.audit_quarantine q""");
             ResultSet rs = statement.executeQuery()) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo("appointment.audit.v1");
            assertThat(rs.getInt(2)).isEqualTo(2);
            assertThat(rs.getLong(3)).isEqualTo(41L);
            assertThat(new String(rs.getBytes(4), StandardCharsets.UTF_8)).isEqualTo("Booking:1");
            assertThat(new String(rs.getBytes(5), StandardCharsets.UTF_8)).isEqualTo("{not json");
            assertThat(rs.getString(6)).isEqualTo("abc");
            assertThat(rs.getString(7)).isEqualTo("java.lang.IllegalStateException");
            assertThat(rs.getTimestamp(8).toInstant()).isEqualTo(NOW);
            assertThat(rs.getString(9)).doesNotContain("patient 7");
            assertThat(rs.next()).isFalse();
        }
        assertThat(store.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("a key and value that are not UTF-8 are stored byte for byte, never re-encoded")
    void bytesThatAreNotUtf8StoredUntouched() throws Exception {
        byte[] key = {'B', (byte) 0xFF, ':', (byte) 0xC3};
        byte[] value = {'{', (byte) 0xC3, (byte) 0x28, 0, (byte) 0xFE, '}'};

        quarantine.store(new ConsumerRecord<>("appointment.audit.v1", 0, 3L, key, value),
                new IllegalArgumentException());

        try (Connection owner = AuditDatabase.asOwner();
             PreparedStatement statement = owner.prepareStatement(
                     "SELECT record_key, record_value FROM audit.audit_quarantine");
             ResultSet rs = statement.executeQuery()) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getBytes(1)).isEqualTo(key);
            assertThat(rs.getBytes(2)).isEqualTo(value);
        }
    }

    @Test
    @DisplayName("a header holding NUL or bytes that are not UTF-8 is stored, with U+FFFD for them, so the record is never retried forever")
    void headerWithNulOrBadBytesStored() throws Exception {
        ConsumerRecord<byte[], byte[]> record = new ConsumerRecord<>("appointment.audit.v1", 1, 9L, null, null);
        record.headers().add(new RecordHeader("x-note", new byte[] {'a', 0, 'b'}));
        record.headers().add(new RecordHeader("x-bin", new byte[] {(byte) 0xFF}));
        record.headers().add(new RecordHeader("x-na\u0000me", utf8("v")));
        record.headers().add(new RecordHeader("x-empty", null));
        record.headers().add(new RecordHeader("ce_id", utf8("abc")));

        quarantine.store(record, new IllegalArgumentException());

        try (Connection owner = AuditDatabase.asOwner();
             PreparedStatement statement = owner.prepareStatement("""
                     SELECT headers->>'x-note', headers->>'x-bin', headers->>'x-na�me', headers->'x-empty',
                            headers->>'ce_id', record_key, record_value
                     FROM audit.audit_quarantine""");
             ResultSet rs = statement.executeQuery()) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo("a�b");
            assertThat(rs.getString(2)).isEqualTo("�");
            assertThat(rs.getString(3)).isEqualTo("v");
            assertThat(rs.getString(4)).isEqualTo("null");
            assertThat(rs.getString(5)).isEqualTo("abc");
            assertThat(rs.getBytes(6)).isNull();
            assertThat(rs.getBytes(7)).isNull();
        }
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}

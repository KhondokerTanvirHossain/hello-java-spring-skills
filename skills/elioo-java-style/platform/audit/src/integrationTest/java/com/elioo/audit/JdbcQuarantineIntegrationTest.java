package com.elioo.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import com.elioo.audit.adapter.in.messaging.JdbcQuarantine;

import tools.jackson.databind.json.JsonMapper;

@DisplayName("JdbcQuarantine")
class JdbcQuarantineIntegrationTest {

    @Test
    @DisplayName("it stores the raw record as the runtime user: bytes, headers, source, error class and time, never the message")
    void storesTheRawRecordAsTheRuntimeUser() throws Exception {
        Instant now = Instant.parse("2026-12-06T10:15:30Z");
        DriverManagerDataSource dataSource = new DriverManagerDataSource(AuditDatabase.POSTGRES.getJdbcUrl(),
                AuditDatabase.RUNTIME, AuditDatabase.RUNTIME_PASSWORD);
        JdbcQuarantine quarantine = new JdbcQuarantine(JdbcClient.create(dataSource), JsonMapper.builder().build(),
                Clock.fixed(now, ZoneOffset.UTC));
        ConsumerRecord<String, String> record = new ConsumerRecord<>("appointment.audit.v1", 2, 41L, "Booking:1", "{not json");
        record.headers().add(new RecordHeader("ce_id", "abc".getBytes(StandardCharsets.UTF_8)));

        quarantine.store(record, new IllegalStateException("the message may quote data: patient 7"));

        try (Connection owner = AuditDatabase.asOwner();
             PreparedStatement statement = owner.prepareStatement("""
                     SELECT topic, partition, record_offset, record_key, record_value, headers->>'ce_id',
                            error_class, quarantined_at FROM audit.audit_quarantine""");
             ResultSet rs = statement.executeQuery()) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo("appointment.audit.v1");
            assertThat(rs.getInt(2)).isEqualTo(2);
            assertThat(rs.getLong(3)).isEqualTo(41L);
            assertThat(new String(rs.getBytes(4), StandardCharsets.UTF_8)).isEqualTo("Booking:1");
            assertThat(new String(rs.getBytes(5), StandardCharsets.UTF_8)).isEqualTo("{not json");
            assertThat(rs.getString(6)).isEqualTo("abc");
            assertThat(rs.getString(7)).isEqualTo("java.lang.IllegalStateException");
            assertThat(rs.getTimestamp(8).toInstant()).isEqualTo(now);
            assertThat(rs.next()).isFalse();
        } finally {
            try (Connection owner = AuditDatabase.asOwner(); Statement statement = owner.createStatement()) {
                statement.executeUpdate("TRUNCATE audit.audit_quarantine");
            }
        }
    }
}

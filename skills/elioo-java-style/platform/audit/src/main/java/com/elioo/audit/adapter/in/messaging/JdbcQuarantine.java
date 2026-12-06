package com.elioo.audit.adapter.in.messaging;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.elioo.audit.core.messaging.Quarantine;
import com.elioo.audit.core.util.Ids;

import tools.jackson.databind.json.JsonMapper;

/**
 * The inbound messaging adapter's {@link Quarantine}, in {@code audit.audit_quarantine}: the raw key and
 * value as bytes, the headers as JSON (name to value text, a repeated name keeps its last), the failure's
 * class name and never its message, the time from the {@link Clock}.
 */
public class JdbcQuarantine implements Quarantine {

    private final JdbcClient jdbcClient;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public JdbcQuarantine(JdbcClient jdbcClient, JsonMapper jsonMapper, Clock clock) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public void store(ConsumerRecord<?, ?> record, Exception failure) {
        Map<String, String> headers = new LinkedHashMap<>();
        for (Header header : record.headers()) {
            headers.put(header.key(), header.value() == null ? null : new String(header.value(), StandardCharsets.UTF_8));
        }
        jdbcClient.sql("""
                INSERT INTO audit.audit_quarantine (id, topic, partition, record_offset, record_key, record_value,
                    headers, error_class, quarantined_at)
                VALUES (:id, :topic, :partition, :offset, :key, :value, :headers::jsonb, :errorClass, :at)
                """)
                .param("id", Ids.newId())
                .param("topic", record.topic())
                .param("partition", record.partition())
                .param("offset", record.offset())
                .param("key", bytes(record.key()))
                .param("value", bytes(record.value()))
                .param("headers", jsonMapper.writeValueAsString(headers))
                .param("errorClass", failure.getClass().getName())
                .param("at", Timestamp.from(Instant.now(clock)))
                .update();
    }

    private static byte[] bytes(Object content) {
        return switch (content) {
            case null -> null;
            case byte[] raw -> raw;
            default -> content.toString().getBytes(StandardCharsets.UTF_8);
        };
    }
}

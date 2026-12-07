package com.elioo.gateway.activity;

import java.util.HashMap;
import java.util.Map;

import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.common.serialization.StringSerializer;

/**
 * The activity producer's settings (A§5.6). Activity is high-volume and low-value, so it never waits:
 * {@code acks=1}, no idempotence, 50 ms of batching, and a send that cannot start within one second fails.
 * Extra settings from the environment (SASL) go in first and cannot change these.
 */
final class ActivityProducers {

    private ActivityProducers() {
    }

    static Producer<String, String> create(ActivityProperties properties) {
        return new KafkaProducer<>(settings(properties));
    }

    static Map<String, Object> settings(ActivityProperties properties) {
        Map<String, Object> settings = new HashMap<>(properties.kafka());
        settings.put("bootstrap.servers", properties.bootstrapServers());
        settings.put("key.serializer", StringSerializer.class.getName());
        settings.put("value.serializer", StringSerializer.class.getName());
        settings.put("client.id", "gateway-activity");
        settings.put("acks", "1");
        settings.put("enable.idempotence", "false");
        settings.put("linger.ms", "50");
        settings.put("max.block.ms", "1000");
        settings.put("buffer.memory", "8388608");
        settings.put("request.timeout.ms", "2000");
        settings.put("delivery.timeout.ms", "5000");
        settings.put("compression.type", "zstd");
        return settings;
    }
}

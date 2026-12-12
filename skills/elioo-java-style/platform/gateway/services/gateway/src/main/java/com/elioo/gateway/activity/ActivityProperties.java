package com.elioo.gateway.activity;

import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Where and how activity records leave (A§5.6).
 *
 * @param enabled          whether records are made; with it on, {@code bootstrapServers} must be set
 * @param topic            the topic they go to
 * @param queueCapacity    how many records wait for the sender; a full queue drops the newest
 * @param bootstrapServers the Kafka brokers
 * @param kafka            extra producer settings (SASL in Kubernetes); the fixed ones in
 *                         {@link ActivityProducers} always win
 */
@ConfigurationProperties("elioo.gateway.activity")
public record ActivityProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("gateway.activity.v1") String topic,
        @DefaultValue("10000") int queueCapacity,
        String bootstrapServers,
        @DefaultValue Map<String, String> kafka) {

    /**
     * Never the values of {@code kafka}: a SASL login holds a password (D17, P32). Its keys only, and {@code none}
     * for a null or empty map.
     */
    @Override
    public String toString() {
        return "ActivityProperties[enabled=" + enabled + ", topic=" + topic + ", queueCapacity=" + queueCapacity
                + ", bootstrapServers=" + bootstrapServers + ", kafka="
                + (kafka == null || kafka.isEmpty() ? "none" : kafka.keySet()) + "]";
    }
}

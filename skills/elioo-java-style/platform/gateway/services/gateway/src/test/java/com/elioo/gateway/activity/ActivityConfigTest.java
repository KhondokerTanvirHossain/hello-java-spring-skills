package com.elioo.gateway.activity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.api.Test;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class ActivityConfigTest {

    @Test
    void enabledWithoutBootstrapServersRefusesStartup() {
        ActivityProperties properties = new ActivityProperties(true, "gateway.activity.v1", 10, "  ", Map.of());

        assertThatThrownBy(() -> new ActivityConfig().activityQueue(properties, new SimpleMeterRegistry()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("KAFKA_BOOTSTRAP_SERVERS");
    }

    @Test
    void producerSettingsAreTheFixedOnesAndExtrasCannotChangeThem() {
        ActivityProperties properties = new ActivityProperties(true, "gateway.activity.v1", 10, "kafka:9092",
                Map.of("acks", "all", "security.protocol", "SASL_SSL"));

        Map<String, Object> settings = ActivityProducers.settings(properties);

        assertThat(settings).containsEntry("acks", "1").containsEntry("enable.idempotence", "false")
                .containsEntry("linger.ms", "50").containsEntry("max.block.ms", "1000")
                .containsEntry("buffer.memory", "8388608").containsEntry("request.timeout.ms", "2000")
                .containsEntry("delivery.timeout.ms", "5000").containsEntry("compression.type", "zstd")
                .containsEntry("bootstrap.servers", "kafka:9092").containsEntry("security.protocol", "SASL_SSL");
    }
}

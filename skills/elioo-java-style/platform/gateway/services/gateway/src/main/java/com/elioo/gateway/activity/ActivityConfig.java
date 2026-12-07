package com.elioo.gateway.activity;

import java.time.Clock;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.micrometer.core.instrument.MeterRegistry;
import tools.jackson.databind.json.JsonMapper;

/**
 * Wires activity records (A§5.6). With {@code elioo.gateway.activity.enabled=false} none of it exists and
 * no record is made; enabled with no bootstrap servers refuses startup.
 */
@Configuration
@EnableConfigurationProperties(ActivityProperties.class)
@ConditionalOnProperty(name = "elioo.gateway.activity.enabled", havingValue = "true", matchIfMissing = true)
public class ActivityConfig {

    @Bean
    ActivityQueue activityQueue(ActivityProperties properties, MeterRegistry meters) {
        if (properties.bootstrapServers() == null || properties.bootstrapServers().isBlank()) {
            throw new IllegalStateException("activity records are enabled but KAFKA_BOOTSTRAP_SERVERS is empty: "
                    + "set it, or set ACTIVITY_ENABLED=false");
        }
        return new ActivityQueue(properties.queueCapacity(), meters);
    }

    @Bean
    ActivityRecorder activityRecorder(ActivityQueue queue, Clock clock) {
        return new ActivityRecorder(queue, clock);
    }

    @Bean
    ActivitySender activitySender(ActivityQueue queue, ActivityProperties properties, JsonMapper json,
            MeterRegistry meters) {
        return new ActivitySender(queue, ActivityProducers.create(properties), properties.topic(), json, meters);
    }
}

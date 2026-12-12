package com.elioo.gateway.activity;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** {@code elioo.gateway.activity.*}: a SASL password in {@code kafka} never reaches a log line through the record's text (D17, P32). */
@DisplayName("ActivityProperties")
class ActivityPropertiesTest {

    @Test
    @DisplayName("toString hides the secret")
    void toStringHidesTheSecret() {
        ActivityProperties properties = new ActivityProperties(true, "gateway.activity.v1", 10, "kafka:9092",
                Map.of("sasl.jaas.config", "PlainLoginModule required username=\"u\" password=\"s3cr3t-value\";",
                        "security.protocol", "SASL_SSL"));

        assertThat(properties.toString()).doesNotContain("s3cr3t-value").contains("sasl.jaas.config")
                .contains("security.protocol").contains("topic=gateway.activity.v1");
    }

    @Test
    @DisplayName("toString shows none for a null or an empty kafka map")
    void toStringShowsNoneForANullOrEmptyKafkaMap() {
        ActivityProperties withNull = new ActivityProperties(true, "gateway.activity.v1", 10, "kafka:9092", null);
        ActivityProperties withEmpty = new ActivityProperties(true, "gateway.activity.v1", 10, "kafka:9092", Map.of());

        assertThat(withNull.toString()).contains("kafka=none").isEqualTo(withEmpty.toString());
    }
}

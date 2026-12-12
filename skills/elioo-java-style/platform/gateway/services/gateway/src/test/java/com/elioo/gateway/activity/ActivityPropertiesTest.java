package com.elioo.gateway.activity;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

class ActivityPropertiesTest {

    @Test
    void toStringHidesTheSecret() {
        ActivityProperties properties = new ActivityProperties(true, "gateway.activity.v1", 10, "kafka:9092",
                Map.of("sasl.jaas.config", "PlainLoginModule required username=\"u\" password=\"s3cr3t-value\";",
                        "security.protocol", "SASL_SSL"));

        assertThat(properties.toString()).doesNotContain("s3cr3t-value").contains("sasl.jaas.config")
                .contains("security.protocol").contains("topic=gateway.activity.v1");
    }
}

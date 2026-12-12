package com.elioo.gateway.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class TenancyPropertiesToStringTest {

    @Test
    void toStringHidesTheSecret() {
        TenancyProperties properties = new TenancyProperties("platform.tenant.v1", "kafka:9092",
                Map.of("sasl.jaas.config", "PlainLoginModule required username=\"u\" password=\"s3cr3t-value\";"),
                true, List.of(), null);

        assertThat(properties.toString()).doesNotContain("s3cr3t-value").contains("sasl.jaas.config")
                .contains("topic=platform.tenant.v1");
    }
}

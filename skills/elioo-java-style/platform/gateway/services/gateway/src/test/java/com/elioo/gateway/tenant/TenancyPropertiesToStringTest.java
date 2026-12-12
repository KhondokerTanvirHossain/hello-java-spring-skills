package com.elioo.gateway.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@code elioo.gateway.tenancy.*}: a SASL password in {@code kafka} never reaches a log line through the record's text,
 * and the nested route groups and sign-in settings print only the fields their own {@code toString} names (D17, P32).
 */
@DisplayName("TenancyProperties")
class TenancyPropertiesToStringTest {

    @Test
    @DisplayName("toString hides the secret")
    void toStringHidesTheSecret() {
        TenancyProperties properties = new TenancyProperties("platform.tenant.v1", "kafka:9092",
                Map.of("sasl.jaas.config", "PlainLoginModule required username=\"u\" password=\"s3cr3t-value\";"),
                true, List.of(), null);

        assertThat(properties.toString()).doesNotContain("s3cr3t-value").contains("sasl.jaas.config")
                .contains("topic=platform.tenant.v1");
    }

    @Test
    @DisplayName("toString shows none for a null or an empty kafka map")
    void toStringShowsNoneForANullOrEmptyKafkaMap() {
        TenancyProperties withNull = new TenancyProperties("platform.tenant.v1", "kafka:9092", null, true, List.of(),
                null);
        TenancyProperties withEmpty = new TenancyProperties("platform.tenant.v1", "kafka:9092", Map.of(), true,
                List.of(), null);

        assertThat(withNull.toString()).contains("kafka=none").isEqualTo(withEmpty.toString());
    }

    @Test
    @DisplayName("toString prints the groups and sign-in through their explicit field lists")
    void toStringPrintsTheNestedRecordsFieldByField() {
        RouteGroup group = new RouteGroup("staff", TenantMode.REALM, false, true, List.of("admin.example.test"),
                List.of("/api/**"));
        TenancyProperties properties = new TenancyProperties("platform.tenant.v1", "kafka:9092", Map.of(), true,
                List.of(group), new TenancyProperties.SignIn(true));

        assertThat(properties.toString()).isEqualTo("TenancyProperties[topic=platform.tenant.v1,"
                + " bootstrapServers=kafka:9092, kafka=none, feedEnabled=true,"
                + " groups=[RouteGroup[name=staff, mode=REALM, platform=false, tenantHosts=true,"
                + " hosts=[admin.example.test], paths=[/api/**]]], signIn=SignIn[tenantCodePage=true]]");
    }
}

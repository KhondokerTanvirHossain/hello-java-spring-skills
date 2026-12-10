package com.elioo.gateway.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The copied registry schema and the enums must say the same thing. */
class TenantRecordContractTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static JsonNode load(String name) throws IOException {
        try (InputStream in = TenantRecordContractTest.class.getResourceAsStream("/tenancy/" + name)) {
            return JSON.readTree(in);
        }
    }

    private static Set<String> strings(JsonNode array) {
        Set<String> values = new HashSet<>();
        array.forEach(n -> values.add(n.asString()));
        return values;
    }

    @Test
    void everySchemaStatusIsKnown() throws IOException {
        JsonNode schema = load("platform.tenant.v1.schema.json");

        assertThat(strings(schema.at("/properties/status/enum")))
                .isEqualTo(new HashSet<>(Arrays.stream(TenantStatus.values()).map(TenantStatus::wire).toList()));
    }

    @Test
    void everySchemaModeIsKnown() throws IOException {
        JsonNode schema = load("platform.tenant.v1.schema.json");

        assertThat(strings(schema.at("/properties/modes/items/enum")))
                .isEqualTo(new HashSet<>(Arrays.stream(TenantMode.values()).map(TenantMode::wire).toList()));
    }

    @Test
    void exampleHasEverySchemaRequiredField() throws IOException {
        JsonNode schema = load("platform.tenant.v1.schema.json");
        JsonNode example = load("tenant-record-example.json");

        for (String required : strings(schema.get("required"))) {
            assertThat(example.has(required)).as(required).isTrue();
        }
        assertThat(example.at("/identity/realm").asString()).isEqualTo("t-acme");
    }
}

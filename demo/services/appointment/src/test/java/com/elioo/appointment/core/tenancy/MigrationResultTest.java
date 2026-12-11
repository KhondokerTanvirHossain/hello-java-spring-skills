package com.elioo.appointment.core.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SchemaRegistryConfig;
import com.networknt.schema.SpecificationVersion;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * One schema's migration result (P51): what the migrator logs, and the {@code platform.tenant-migration.v1} value it
 * publishes, which is exactly the contract's six fields, valid against the contract's JSON Schema.
 */
@DisplayName("MigrationResult")
class MigrationResultTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Schema MIGRATION = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12,
                    registry -> registry.schemaRegistryConfig(SchemaRegistryConfig.builder().formatAssertionsEnabled(true).build()))
            .getSchema(read("/tenancy/platform.tenant-migration.v1.schema.json"));
    private static final Instant AT = Instant.parse("2026-12-08T09:31:00Z");

    @Test
    @DisplayName("a success is the contract's six fields, status succeeded, error null")
    void succeededIsTheContractsSixFields() {
        MigrationResult result = new MigrationResult("north-clinic", "meds", "meds", MigrationResult.Status.SUCCEEDED,
                null, AT, "shared-1", 3, 42);

        String json = result.toEventJson(JSON);

        assertThat(MIGRATION.validate(json, InputFormat.JSON)).isEmpty();
        JsonNode node = JSON.readTree(json);
        assertThat(node.properties().stream().map(Map.Entry::getKey).toList())
                .containsExactly("tenantId", "service", "context", "status", "error", "at");
        assertThat(node.path("tenantId").asString()).isEqualTo("north-clinic");
        assertThat(node.path("status").asString()).isEqualTo("succeeded");
        assertThat(node.path("error").isNull()).isTrue();
        assertThat(node.path("at").asString()).isEqualTo("2026-12-08T09:31:00Z");
    }

    @Test
    @DisplayName("a failure carries the error's class name and is valid; the database, changesets and time stay out")
    void failedCarriesTheErrorClass() {
        MigrationResult result = new MigrationResult("beta", "meds", "meds", MigrationResult.Status.FAILED,
                "SQLException", AT, "shared-1", 0, 7);

        String json = result.toEventJson(JSON);

        assertThat(MIGRATION.validate(json, InputFormat.JSON)).isEmpty();
        assertThat(JSON.readTree(json).path("status").asString()).isEqualTo("failed");
        assertThat(JSON.readTree(json).path("error").asString()).isEqualTo("SQLException");
        assertThat(json).doesNotContain("shared-1").doesNotContain("changesets");
    }

    private static String read(String path) {
        try (InputStream in = MigrationResultTest.class.getResourceAsStream(path)) {
            assertThat(in).as(path).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(path, e);
        }
    }
}

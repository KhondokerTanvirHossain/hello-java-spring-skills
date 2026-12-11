package com.elioo.tenants;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

/** The four event schemas are on the main classpath (R-C) and the validator reads them. */
@DisplayName("The event JSON Schemas")
class EventSchemasTest {

    @ParameterizedTest
    @ValueSource(strings = {"platform.tenant.v1", "platform.tenant-migration.v1", "platform.tenant-command.v1",
        "platform.tenant-command-result.v1"})
    @DisplayName("each loads from the classpath and refuses an empty object")
    void eachSchemaLoads(String topic) throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/tenancy/" + topic + ".schema.json")) {
            assertThat(in).as(topic).isNotNull();
            Schema schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            assertThat(schema.validate("{}", InputFormat.JSON)).as(topic).isNotEmpty();
        }
    }
}

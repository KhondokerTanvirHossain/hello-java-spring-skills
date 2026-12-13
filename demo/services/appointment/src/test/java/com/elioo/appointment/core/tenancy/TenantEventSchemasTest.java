package com.elioo.appointment.core.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.networknt.schema.Error;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SchemaRegistryConfig;
import com.networknt.schema.SpecificationVersion;

/**
 * The tenant topics' values are contracts with the registry, the gateway and the services (P51): the four JSON
 * Schemas under test resources pin them, and each example is a record the registry may write.
 */
@DisplayName("Tenant event schemas")
class TenantEventSchemasTest {

    private static final SchemaRegistry REGISTRY = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12,
            // Draft 2020-12 only annotates format; the contract asserts it (date-time, uuid, hostname).
            registry -> registry.schemaRegistryConfig(SchemaRegistryConfig.builder().formatAssertionsEnabled(true).build()));
    private static final Schema TENANT = schema("platform.tenant.v1.schema.json");
    private static final Schema MIGRATION = schema("platform.tenant-migration.v1.schema.json");
    private static final Schema COMMAND = schema("platform.tenant-command.v1.schema.json");
    private static final Schema RESULT = schema("platform.tenant-command-result.v1.schema.json");

    @Test
    @DisplayName("the active tenant example is valid")
    void activeExampleIsValid() {
        assertThat(errors(TENANT, example("tenant-active"))).isEmpty();
    }

    @Test
    @DisplayName("the removed tenant example is valid")
    void removedExampleIsValid() {
        assertThat(errors(TENANT, example("tenant-removed"))).isEmpty();
    }

    @Test
    @DisplayName("a slug in upper case is refused")
    void uppercaseSlugIsRefused() {
        String json = example("tenant-active").replace("\"id\": \"alpha\"", "\"id\": \"Alpha\"");

        assertThat(json).contains("\"Alpha\"");
        assertThat(errors(TENANT, json)).isNotEmpty();
    }

    @Test
    @DisplayName("a tenant without a name is refused")
    void missingNameIsRefused() {
        String json = example("tenant-active").replaceFirst("\\s*\"name\": \"[^\"]*\",", "");

        assertThat(json).doesNotContain("\"name\"");
        assertThat(errors(TENANT, json)).isNotEmpty();
    }

    @Test
    @DisplayName("a mode outside realm, organization and api-client is refused")
    void unknownModeIsRefused() {
        String json = example("tenant-active").replace("\"realm\",", "\"sso\",");

        assertThat(json).contains("\"sso\"");
        assertThat(errors(TENANT, json)).isNotEmpty();
    }

    @Test
    @DisplayName("a field the schema does not name is refused")
    void unknownTopLevelFieldIsRefused() {
        String json = example("tenant-active").replaceFirst("\\{", "{\"colour\": \"blue\",");

        assertThat(errors(TENANT, json)).isNotEmpty();
    }

    @Test
    @DisplayName("the succeeded and the failed migration examples are valid")
    void migrationExamplesAreValid() {
        assertThat(errors(MIGRATION, example("migration-succeeded"))).isEmpty();
        assertThat(errors(MIGRATION, example("migration-failed"))).isEmpty();
    }

    @Test
    @DisplayName("a failed migration without an error is refused")
    void failedMigrationWithoutErrorIsRefused() {
        String json = example("migration-failed").replaceFirst("\"error\": \"[^\"]*\"", "\"error\": null");

        assertThat(json).contains("\"error\": null");
        assertThat(errors(MIGRATION, json)).isNotEmpty();
    }

    @Test
    @DisplayName("an error that is not a class name is refused")
    void errorWithSpacesIsRefused() {
        String json = example("migration-failed").replaceFirst("\"error\": \"[^\"]*\"", "\"error\": \"could not connect\"");

        assertThat(json).contains("could not connect");
        assertThat(errors(MIGRATION, json)).isNotEmpty();
    }

    @Test
    @DisplayName("the export command and its succeeded and failed results are valid")
    void commandExamplesAreValid() {
        assertThat(errors(COMMAND, example("command-export"))).isEmpty();
        assertThat(errors(RESULT, example("result-export-succeeded"))).isEmpty();
        assertThat(errors(RESULT, example("result-export-failed"))).isEmpty();
    }

    @Test
    @DisplayName("a command kind other than export and remove-audit is refused")
    void unknownCommandKindIsRefused() {
        String json = example("command-export").replace("\"export\"", "\"purge\"");

        assertThat(json).contains("\"purge\"");
        assertThat(errors(COMMAND, json)).isNotEmpty();
    }

    @Test
    @DisplayName("a succeeded export result without a sha256 is refused")
    void succeededExportWithoutSha256IsRefused() {
        String json = example("result-export-succeeded").replaceFirst("\"sha256\": \"[^\"]*\"", "\"sha256\": null");

        assertThat(json).contains("\"sha256\": null");
        assertThat(errors(RESULT, json)).isNotEmpty();
    }

    @Test
    @DisplayName("an at that is no date-time is refused: format is asserted, not only annotated")
    void atThatIsNoDateTimeIsRefused() {
        String json = example("migration-succeeded").replaceFirst("\"at\": \"[^\"]*\"", "\"at\": \"yesterday\"");

        assertThat(json).contains("\"yesterday\"");
        assertThat(errors(MIGRATION, json)).isNotEmpty();
    }

    @Test
    @DisplayName("a commandId that is no UUID is refused")
    void commandIdThatIsNoUuidIsRefused() {
        String json = example("command-export").replaceFirst("\"commandId\": \"[^\"]*\"", "\"commandId\": \"cmd-1\"");

        assertThat(json).contains("\"cmd-1\"");
        assertThat(errors(COMMAND, json)).isNotEmpty();
    }

    @Test
    @DisplayName("an audit retention is with-data or a period of years, months and days; P alone is no period and is refused")
    void auditRetentionIsAPeriodOrWithData() {
        String json = example("tenant-active");
        assertThat(json).contains("\"auditRetention\": \"P7Y\"");

        for (String period : new String[] {"P7Y", "P1Y6M", "P6M", "P30D", "P1Y2M3D", "with-data"}) {
            assertThat(errors(TENANT, json.replace("\"P7Y\"", "\"" + period + "\""))).as(period).isEmpty();
        }
        for (String period : new String[] {"P", "PY", "P1W", "7Y", "P1.5Y"}) {
            assertThat(errors(TENANT, json.replace("\"P7Y\"", "\"" + period + "\""))).as(period).isNotEmpty();
        }
    }

    @Test
    @DisplayName("an empty name is refused")
    void emptyNameIsRefused() {
        String json = example("tenant-active").replaceFirst("\"name\": \"[^\"]*\"", "\"name\": \"\"");

        assertThat(json).contains("\"name\": \"\"");
        assertThat(errors(TENANT, json)).isNotEmpty();
    }

    private static List<Error> errors(Schema schema, String json) {
        return schema.validate(json, InputFormat.JSON);
    }

    private static Schema schema(String name) {
        return REGISTRY.getSchema(read("/tenancy/" + name));
    }

    private static String example(String name) {
        return read("/tenancy/examples/" + name + ".json");
    }

    private static String read(String path) {
        try (InputStream in = TenantEventSchemasTest.class.getResourceAsStream(path)) {
            assertThat(in).as(path).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(path, e);
        }
    }
}

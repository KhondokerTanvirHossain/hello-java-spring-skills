package com.elioo.tenants.messaging;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.regex.Pattern;

import com.networknt.schema.Error;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * One schema's migration result, as a service's migrator reports it on {@code platform.tenant-migration.v1} (R3, I1).
 *
 * @param tenantId the tenant migrated
 * @param service  the service whose migrator reports
 * @param context  the bounded context whose schema was migrated
 * @param status   {@code succeeded} or {@code failed}
 * @param error    why it failed (a class name, never a secret); null when it succeeded
 * @param at       when the migrator made the report, on its own clock
 */
public record MigrationReport(String tenantId, String service, String context, String status, String error, Instant at) {

    public static final String TOPIC = "platform.tenant-migration.v1";
    public static final String SUCCEEDED = "succeeded";
    public static final String FAILED = "failed";

    private static final String SCHEMA = "/tenancy/platform.tenant-migration.v1.schema.json";
    /** The registry's own table admits only this service name, which is narrower than the contract's. */
    private static final Pattern SERVICE = Pattern.compile("^[a-z][a-z0-9-]{0,62}$");
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final Schema VALIDATOR = loadSchema();

    private static Schema loadSchema() {
        try (InputStream in = MigrationReport.class.getResourceAsStream(SCHEMA)) {
            if (in == null) {
                throw new IllegalStateException("the schema " + SCHEMA + " is not on the classpath");
            }
            return SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** True when the report failed. */
    public boolean failed() {
        return FAILED.equals(status);
    }

    /**
     * Reads a report, checked against the topic's JSON Schema.
     *
     * @throws IllegalArgumentException the value is not JSON, breaks the schema (the message names the places, never a
     *                                  value), or names a service the registry cannot keep
     */
    public static MigrationReport parse(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException("the report is empty");
        }
        JsonNode node;
        try {
            node = MAPPER.readTree(json);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("the report is not JSON");
        }
        List<Error> errors = VALIDATOR.validate(json, InputFormat.JSON);
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException("the report breaks " + TOPIC + ": "
                    + String.join(", ", errors.stream().map(e -> e.getInstanceLocation() + " " + e.getKeyword()).toList()));
        }
        String service = node.get("service").stringValue();
        if (!SERVICE.matcher(service).matches()) {
            throw new IllegalArgumentException("the report names a service that is not a service name");
        }
        Instant at;
        try {
            at = OffsetDateTime.parse(node.get("at").stringValue()).toInstant();
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("the report's at is not a date-time");
        }
        JsonNode error = node.get("error");
        return new MigrationReport(node.get("tenantId").stringValue(), service, node.get("context").stringValue(),
                node.get("status").stringValue(), error == null || error.isNull() ? null : error.stringValue(), at);
    }
}

package com.elioo.tenants.messaging;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;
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
 * One service's answer to a tenant command, as it arrives on {@code platform.tenant-command-result.v1} (R4, I3).
 *
 * @param commandId the command answered
 * @param tenantId  the tenant
 * @param kind      {@code export} or {@code remove-audit}
 * @param service   the service that answers
 * @param context   its bounded context
 * @param status    {@code succeeded} or {@code failed}
 * @param location  where an export was written, or null
 * @param sha256    the export's SHA-256 in hex, or null
 * @param bytes     the export's size, or null
 * @param error     why it failed (a class name, never a secret), or null
 * @param at        when the service answered, on its own clock
 */
public record CommandResult(UUID commandId, String tenantId, String kind, String service, String context, String status,
        String location, String sha256, Long bytes, String error, Instant at) {

    public static final String TOPIC = "platform.tenant-command-result.v1";
    public static final String SUCCEEDED = "succeeded";
    public static final String FAILED = "failed";

    private static final String SCHEMA = "/tenancy/platform.tenant-command-result.v1.schema.json";
    /** The registry's own table admits only this service name, which is narrower than the contract's. */
    private static final Pattern SERVICE = Pattern.compile("^[a-z][a-z0-9-]{0,62}$");
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final Schema VALIDATOR = loadSchema();

    private static Schema loadSchema() {
        try (InputStream in = CommandResult.class.getResourceAsStream(SCHEMA)) {
            if (in == null) {
                throw new IllegalStateException("the schema " + SCHEMA + " is not on the classpath");
            }
            return SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** True when the service did what it was asked. */
    public boolean succeeded() {
        return SUCCEEDED.equals(status);
    }

    /**
     * Reads a result, checked against the topic's JSON Schema.
     *
     * @throws IllegalArgumentException the value is not JSON, breaks the schema (the message names the places, never a
     *                                  value), or names a service the registry cannot keep
     */
    public static CommandResult parse(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException("the result is empty");
        }
        JsonNode node;
        try {
            node = MAPPER.readTree(json);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("the result is not JSON");
        }
        List<Error> errors = VALIDATOR.validate(json, InputFormat.JSON);
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException("the result breaks " + TOPIC + ": "
                    + String.join(", ", errors.stream().map(e -> e.getInstanceLocation() + " " + e.getKeyword()).toList()));
        }
        String service = node.get("service").stringValue();
        if (!SERVICE.matcher(service).matches()) {
            throw new IllegalArgumentException("the result names a service that is not a service name");
        }
        UUID commandId;
        Instant at;
        try {
            commandId = UUID.fromString(node.get("commandId").stringValue());
            at = OffsetDateTime.parse(node.get("at").stringValue()).toInstant();
        } catch (IllegalArgumentException | DateTimeParseException e) {
            throw new IllegalArgumentException("the result's commandId or at is not what the contract says");
        }
        return new CommandResult(commandId, node.get("tenantId").stringValue(), node.get("kind").stringValue(), service,
                node.get("context").stringValue(), node.get("status").stringValue(), text(node, "location"), text(node, "sha256"),
                number(node, "bytes"), text(node, "error"), at);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.stringValue();
    }

    private static Long number(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.longValue();
    }
}

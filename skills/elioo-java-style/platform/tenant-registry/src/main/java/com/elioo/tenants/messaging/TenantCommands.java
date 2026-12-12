package com.elioo.tenants.messaging;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import com.elioo.tenants.core.messaging.CloudEventHeaders;
import com.elioo.tenants.core.messaging.OutboxEvent;
import com.elioo.tenants.core.messaging.OutboxWriter;
import com.elioo.tenants.core.messaging.TraceContextCodec;
import com.elioo.tenants.core.util.Ids;
import com.elioo.tenants.lifecycle.StepFailedException;
import com.elioo.tenants.tenant.CommandResultStore;
import com.elioo.tenants.tenant.TenantEvents;
import com.networknt.schema.Error;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Sends a command to every service on {@code platform.tenant-command.v1} (R4): through the outbox, in the caller's
 * transaction. The key is the slug, the headers are CloudEvents plus {@code tenant-id}, and the value is checked against the
 * topic's JSON Schema before it is written. Only the registry writes the topic (the broker's ACL vouches for it). The same
 * transaction keeps the command's tenant and kind ({@link CommandResultStore#recordCommand}), so an answer is kept only for
 * the tenant and kind its command was about.
 */
public class TenantCommands {

    private static final String SCHEMA = "/tenancy/platform.tenant-command.v1.schema.json";

    private final OutboxWriter writer;
    private final CommandResultStore results;
    private final JsonMapper mapper;
    private final Clock clock;
    private final TraceContextCodec trace;
    private final String source;
    private final Schema schema;

    /**
     * @param serviceName the producing service: {@code ce_source} is {@code /<serviceName>}
     */
    public TenantCommands(OutboxWriter writer, CommandResultStore results, JsonMapper mapper, Clock clock, TraceContextCodec trace,
            String serviceName) {
        this.writer = writer;
        this.results = results;
        this.mapper = mapper;
        this.clock = clock;
        this.trace = trace;
        this.source = "/" + serviceName;
        this.schema = loadSchema();
    }

    private static Schema loadSchema() {
        try (InputStream in = TenantCommands.class.getResourceAsStream(SCHEMA)) {
            if (in == null) {
                throw new IllegalStateException("the schema " + SCHEMA + " is not on the classpath");
            }
            return SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Writes the command to the outbox, with a new command id (a UUIDv7), and keeps its tenant and kind.
     *
     * @param kind {@code export} or {@code remove-audit}
     * @return the command's id
     * @throws IllegalStateException without the caller's transaction
     * @throws StepFailedException   when the command breaks the schema (the message names the places, never a value)
     */
    public UUID send(String tenantId, String kind) {
        UUID commandId = Ids.newId();
        Instant at = clock.instant();
        ObjectNode value = mapper.createObjectNode();
        value.put("commandId", commandId.toString());
        value.put("tenantId", tenantId);
        value.put("kind", kind);
        value.put("at", at.toString());
        String payload = mapper.writeValueAsString(value);
        List<Error> errors = schema.validate(payload, InputFormat.JSON);
        if (!errors.isEmpty()) {
            throw new StepFailedException("the command for tenant " + tenantId + " breaks " + TenantCommand.TOPIC + ": "
                    + errors.stream().map(e -> e.getInstanceLocation() + " " + e.getKeyword()).collect(Collectors.joining(", ")));
        }
        UUID eventId = Ids.newId();
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(CloudEventHeaders.SPEC_VERSION, "1.0");
        headers.put(CloudEventHeaders.ID, eventId.toString());
        headers.put(CloudEventHeaders.TYPE, "platform.tenant-command." + kind);
        headers.put(CloudEventHeaders.SOURCE, source);
        headers.put(CloudEventHeaders.TIME, at.toString());
        headers.put(CloudEventHeaders.CONTENT_TYPE, "application/json");
        headers.put(TenantEvents.TENANT_HEADER, tenantId);
        Map<String, String> current = trace.capture();
        for (String name : List.of(CloudEventHeaders.TRACEPARENT, CloudEventHeaders.BAGGAGE)) {
            String header = current == null ? null : current.get(name);
            if (header != null && !header.isBlank()) {
                headers.put(name, header);
            }
        }
        writer.writeEvents(List.of(new OutboxEvent(eventId, TenantCommand.TOPIC, tenantId, headers, payload)));
        results.recordCommand(commandId, tenantId, kind, at);
        return commandId;
    }
}

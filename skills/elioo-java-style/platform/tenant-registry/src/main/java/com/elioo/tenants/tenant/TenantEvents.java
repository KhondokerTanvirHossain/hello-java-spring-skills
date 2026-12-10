package com.elioo.tenants.tenant;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import com.elioo.tenants.core.messaging.CloudEventHeaders;
import com.elioo.tenants.core.messaging.OutboxEvent;
import com.elioo.tenants.core.messaging.OutboxWriter;
import com.elioo.tenants.core.messaging.TraceContextCodec;
import com.elioo.tenants.core.util.Ids;
import com.elioo.tenants.lifecycle.StepFailedException;
import com.networknt.schema.Error;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

import tools.jackson.databind.json.JsonMapper;

/**
 * Publishes a tenant on {@code platform.tenant.v1} (R1): through the outbox, in the caller's transaction, so the
 * change and its event commit together or not at all. The key is the slug; the value is the contract's JSON
 * ({@link TenantJson}), checked against the topic's JSON Schema before it is written. A removed tenant is never
 * tombstoned: its record stays as proof.
 */
public class TenantEvents {

    public static final String TOPIC = "platform.tenant.v1";
    /** The tenant a record is about, read by the audit service and the consumers' tenant filter. */
    public static final String TENANT_HEADER = "tenant-id";
    private static final String SCHEMA = "/tenancy/platform.tenant.v1.schema.json";

    private final OutboxWriter writer;
    private final JsonMapper mapper;
    private final Clock clock;
    private final TraceContextCodec trace;
    private final String source;
    private final Schema schema;

    /**
     * @param serviceName the producing service: {@code ce_source} is {@code /<serviceName>}
     */
    public TenantEvents(OutboxWriter writer, JsonMapper mapper, Clock clock, TraceContextCodec trace, String serviceName) {
        this.writer = writer;
        this.mapper = mapper;
        this.clock = clock;
        this.trace = trace;
        this.source = "/" + serviceName;
        this.schema = loadSchema();
    }

    private static Schema loadSchema() {
        try (InputStream in = TenantEvents.class.getResourceAsStream(SCHEMA)) {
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
     * Writes the tenant's current record to the outbox: key = id, headers {@code ce_*} (type
     * {@code platform.tenant.<status>}) and {@code tenant-id}.
     *
     * @throws IllegalStateException without the caller's transaction
     * @throws StepFailedException   when the record breaks the schema (the message names the places, never a value)
     */
    public void published(Tenant tenant) {
        String payload = TenantJson.event(tenant, mapper);
        List<Error> errors = schema.validate(payload, InputFormat.JSON);
        if (!errors.isEmpty()) {
            throw new StepFailedException("the record of tenant " + tenant.id() + " breaks " + TOPIC + ": "
                    + errors.stream().map(e -> e.getInstanceLocation() + " " + e.getKeyword()).collect(Collectors.joining(", ")));
        }
        var eventId = Ids.newId();
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(CloudEventHeaders.SPEC_VERSION, "1.0");
        headers.put(CloudEventHeaders.ID, eventId.toString());
        headers.put(CloudEventHeaders.TYPE, "platform.tenant." + tenant.status().json());
        headers.put(CloudEventHeaders.SOURCE, source);
        headers.put(CloudEventHeaders.TIME, clock.instant().toString());
        headers.put(CloudEventHeaders.CONTENT_TYPE, "application/json");
        headers.put(TENANT_HEADER, tenant.id());
        Map<String, String> current = trace.capture();
        for (String name : List.of(CloudEventHeaders.TRACEPARENT, CloudEventHeaders.BAGGAGE)) {
            String value = current == null ? null : current.get(name);
            if (value != null && !value.isBlank()) {
                headers.put(name, value);
            }
        }
        writer.writeEvents(List.of(new OutboxEvent(eventId, TOPIC, tenant.id(), headers, payload)));
    }
}

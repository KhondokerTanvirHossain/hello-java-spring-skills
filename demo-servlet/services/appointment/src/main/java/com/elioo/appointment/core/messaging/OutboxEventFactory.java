package com.elioo.appointment.core.messaging;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import com.elioo.appointment.core.util.Ids;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The outbox rows for one change of a published entity (spec §5.1): the envelope as JSON, the
 * CloudEvents headers, and the request's {@code traceparent} and {@code baggage} (spec §5.5). With a
 * tenant bound (P51) the key is {@code <slug>:<id>} ({@link EventKey}) and the {@code tenant-id}
 * header names the tenant; without one both are as they always were.
 */
public final class OutboxEventFactory {

    private static final String SPEC_VERSION = "1.0";
    private static final String JSON = "application/json";

    private final JsonMapper mapper;
    private final Clock clock;
    private final String source;
    private final Supplier<Map<String, String>> traceHeaders;
    private final Supplier<Optional<String>> tenant;

    /** A factory for a service without tenancy: no event carries a tenant. */
    public OutboxEventFactory(JsonMapper mapper, Clock clock, String serviceName,
            Supplier<Map<String, String>> traceHeaders) {
        this(mapper, clock, serviceName, traceHeaders, Optional::empty);
    }

    /**
     * @param mapper       writes the envelope and the view
     * @param clock        the time of the change ({@code occurredAt}, {@code ce_time})
     * @param serviceName  the producing service ({@code ce_source=/<service>})
     * @param traceHeaders the current request's {@code traceparent} and {@code baggage}; empty (or
     *                     null) outside a trace
     * @param tenant       the tenant bound where the change is written (P51); empty without one
     */
    public OutboxEventFactory(JsonMapper mapper, Clock clock, String serviceName,
            Supplier<Map<String, String>> traceHeaders, Supplier<Optional<String>> tenant) {
        if (serviceName == null || serviceName.isBlank()) {
            throw new IllegalArgumentException("serviceName is required: it is every event's ce_source");
        }
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.source = "/" + serviceName;
        this.traceHeaders = Objects.requireNonNull(traceHeaders, "traceHeaders");
        this.tenant = Objects.requireNonNull(tenant, "tenant");
    }

    /**
     * The events for one change: one event, or for {@code DELETED} two: the {@code DELETED}
     * envelope (data null, whatever {@code data} is), then the tombstone (the key with a null
     * value), so compaction removes the key. The tombstone carries its own {@code ce_id} and no
     * {@code content-type}: it has no content. Both carry the bound tenant, if any, in the key and the
     * {@code tenant-id} header.
     *
     * @param topic   {@code <service>.<entity>.v<n>}
     * @param key     the entity's id
     * @param change  what happened
     * @param version the entity's version after this change, from 1
     * @param data    the topic's public view; required unless {@code change} is {@code DELETED}
     */
    public List<OutboxEvent> eventsFor(String topic, UUID key, ChangeType change, long version, Object data) {
        TopicName name = TopicName.parse(topic);
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(change, "change");
        if (version < 1) {
            throw new IllegalArgumentException("version starts at 1");
        }
        if (data == null && !change.isDeleted()) {
            throw new IllegalArgumentException("data is required on a change other than DELETED");
        }
        Instant now = clock.instant();
        String type = name.service() + "." + name.entity() + "." + change.value();
        Map<String, String> trace = traceContext();
        String tenantId = tenant.get().orElse(null);
        String recordKey = new EventKey(tenantId, key).value();

        ObjectNode envelope = mapper.createObjectNode();
        envelope.put("id", key.toString());
        envelope.put("version", version);
        envelope.put("change", change.value());
        envelope.put("occurredAt", now.toString());
        if (change.isDeleted()) {
            envelope.putNull("data");
        } else {
            envelope.set("data", mapper.valueToTree(data));
        }
        UUID eventId = Ids.newId();
        OutboxEvent event = new OutboxEvent(eventId, topic, recordKey,
                headers(eventId, type, now, trace, tenantId, true), mapper.writeValueAsString(envelope), tenantId);
        if (!change.isDeleted()) {
            return List.of(event);
        }
        UUID tombstoneId = Ids.newId();
        OutboxEvent tombstone = new OutboxEvent(tombstoneId, topic, recordKey,
                headers(tombstoneId, type, now, trace, tenantId, false), null, tenantId);
        return List.of(event, tombstone);
    }

    private Map<String, String> headers(UUID eventId, String type, Instant time, Map<String, String> trace,
            String tenantId, boolean hasContent) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(CloudEventHeaders.SPEC_VERSION, SPEC_VERSION);
        headers.put(CloudEventHeaders.ID, eventId.toString());
        headers.put(CloudEventHeaders.TYPE, type);
        headers.put(CloudEventHeaders.SOURCE, source);
        headers.put(CloudEventHeaders.TIME, time.toString());
        if (hasContent) {
            headers.put(CloudEventHeaders.CONTENT_TYPE, JSON);
        }
        headers.putAll(trace);
        if (tenantId != null) {
            headers.put(CloudEventHeaders.TENANT_ID, tenantId);
        }
        return headers;
    }

    /** Only {@code traceparent} and {@code baggage}, and only when set. */
    private Map<String, String> traceContext() {
        Map<String, String> current = traceHeaders.get();
        Map<String, String> trace = new LinkedHashMap<>();
        if (current == null) {
            return trace;
        }
        for (String header : List.of(CloudEventHeaders.TRACEPARENT, CloudEventHeaders.BAGGAGE)) {
            String value = current.get(header);
            if (value != null && !value.isBlank()) {
                trace.put(header, value);
            }
        }
        return trace;
    }
}

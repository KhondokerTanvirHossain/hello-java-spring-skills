package com.elioo.appointment.core.audit;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.slf4j.MDC;

import com.elioo.appointment.core.filters.MDCKeys;
import com.elioo.appointment.core.messaging.CloudEventHeaders;
import com.elioo.appointment.core.messaging.OutboxEvent;
import com.elioo.appointment.core.messaging.OutboxWriter;
import com.elioo.appointment.core.messaging.TraceContextCodec;
import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.security.CallerArgumentResolver;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import tools.jackson.databind.json.JsonMapper;

/**
 * Records audit events in the caller's transaction (GUIDE §17, accepted: P46): each event is one
 * {@code outbox_event} row, written by {@link OutboxWriter#writeEvents(List)} in the same
 * transaction as the change it describes, so the change and its trail commit or roll back together.
 * Called only from the outbound messaging adapters (ArchUnit {@code audit_outbox_only_in_messaging_adapters}).
 * Outside a transaction it refuses, and nothing is written.
 *
 * <p>The actor is the request's {@link Caller}; with no caller, the job named by {@link AuditJob}
 * ({@code system:<job>}), else {@code system:<service>}. The trace id is the current span's and the
 * client request id the MDC's {@code client-request-id}. The row's key is
 * {@link AuditEvent#key()}, its {@code ce_id} the event's {@code auditId}, its {@code ce_type}
 * {@code <service>.audit}. With a tenant bound (P51) the key starts with it and the row has the {@code tenant-id}
 * header; the {@code tenant_id} column is filled by the transaction, not named (R9).
 */
public class AuditOutbox {

    private final OutboxWriter writer;
    private final AuditEventFactory events;
    private final AuditProperties properties;
    private final TraceContextCodec traceContext;
    private final Tracer tracer;
    private final JsonMapper mapper;
    private final String service;

    public AuditOutbox(OutboxWriter writer, AuditEventFactory events, AuditProperties properties,
            TraceContextCodec traceContext, Tracer tracer, JsonMapper mapper, String service) {
        this.writer = Objects.requireNonNull(writer, "writer");
        this.events = Objects.requireNonNull(events, "events");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.traceContext = Objects.requireNonNull(traceContext, "traceContext");
        this.tracer = Objects.requireNonNull(tracer, "tracer");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.service = Objects.requireNonNull(service, "service");
    }

    /** A write: records the changed fields of {@code before} to {@code after} (null on create or delete). */
    public void changed(String entityType, UUID entityId, Record before, Record after, AuditAction action) {
        write(List.of(events.changed(entityType, entityId, before, after, action, actor(), trace())));
    }

    /** A sensitive read of one record, and why. */
    public void viewed(String entityType, UUID entityId, Record view, String purpose) {
        write(List.of(events.viewed(entityType, entityId, view, purpose, actor(), trace())));
    }

    /** A sensitive read of a page: one event per distinct subject on it. */
    public void viewedPage(String entityType, List<? extends Record> views, String purpose) {
        write(events.viewedPage(entityType, views, purpose, actor(), trace()));
    }

    private void write(List<AuditEvent> recorded) {
        Map<String, String> trace = traceContext.capture();
        writer.writeEvents(recorded.stream().map(event -> row(event, trace)).toList());
    }

    private OutboxEvent row(AuditEvent event, Map<String, String> trace) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(CloudEventHeaders.SPEC_VERSION, "1.0");
        headers.put(CloudEventHeaders.ID, event.auditId().toString());
        headers.put(CloudEventHeaders.TYPE, service + ".audit");
        headers.put(CloudEventHeaders.SOURCE, "/" + service);
        headers.put(CloudEventHeaders.TIME, event.occurredAt().toString());
        headers.put(CloudEventHeaders.CONTENT_TYPE, "application/json");
        headers.putAll(trace);
        if (event.tenantId() != null) {
            headers.put(CloudEventHeaders.TENANT_ID, event.tenantId());
        }
        return new OutboxEvent(event.auditId(), properties.topic(), event.key(), headers,
                mapper.writeValueAsString(event), event.tenantId());
    }

    private AuditActor actor() {
        Caller caller = CallerArgumentResolver.currentOrNull();
        if (caller != null) {
            return AuditActor.of(caller);
        }
        return AuditActor.system(AuditJob.current().orElse(service));
    }

    private AuditTrace trace() {
        Span span = tracer.currentSpan();
        return new AuditTrace(span == null ? null : span.context().traceId(), MDC.get(MDCKeys.CLIENT_REQUEST_ID));
    }
}

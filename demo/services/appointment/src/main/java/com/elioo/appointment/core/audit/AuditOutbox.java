package com.elioo.appointment.core.audit;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiFunction;

import org.slf4j.MDC;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;

import com.elioo.appointment.core.filters.MDCKeys;
import com.elioo.appointment.core.messaging.CloudEventHeaders;
import com.elioo.appointment.core.messaging.OutboxEvent;
import com.elioo.appointment.core.messaging.OutboxWriter;
import com.elioo.appointment.core.messaging.TraceContextCodec;
import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.security.CallerArgumentResolver;
import com.elioo.appointment.core.security.CallerContextFilter;

import io.micrometer.context.ContextSnapshot;
import io.micrometer.context.ContextSnapshotFactory;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/**
 * Records audit events in the caller's transaction (GUIDE §17, accepted: P46): each event is one
 * {@code outbox_event} row, written by {@link OutboxWriter#writeEvents(List)} in the same
 * transaction as the change it describes, so the change and its trail commit or roll back together.
 * Called only from the outbound messaging adapters (ArchUnit {@code audit_outbox_only_in_messaging_adapters}).
 * Outside a transaction the returned {@code Mono} fails with {@link IllegalStateException} and nothing
 * is written.
 *
 * <p>The actor is the request's recorded caller in the Reactor context (the one {@code X-Subject-Ref} may have
 * renamed, P51), else the authenticated caller; with none, the job named by
 * {@link AuditJob} ({@code system:<job>}), else {@code system:<service>}. The trace id and the client
 * request id are read inside the chain with the Reactor context restored, as
 * {@code core/logging/ContextPropagationConfig} restores the MDC keys around every signal, so a write
 * after {@code publishOn} still carries them. The row's key is {@link AuditEvent#key()}, its
 * {@code ce_id} the event's {@code auditId}, its {@code ce_type} {@code <service>.audit}.
 */
public class AuditOutbox {

    private static final ContextSnapshotFactory SNAPSHOTS = ContextSnapshotFactory.builder().build();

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
    public Mono<Void> changed(String entityType, UUID entityId, Record before, Record after, AuditAction action) {
        return write((actor, trace) -> List.of(events.changed(entityType, entityId, before, after, action, actor,
                trace)));
    }

    /** A sensitive read of one record, and why. */
    public Mono<Void> viewed(String entityType, UUID entityId, Record view, String purpose) {
        return write((actor, trace) -> List.of(events.viewed(entityType, entityId, view, purpose, actor, trace)));
    }

    /** A sensitive read of a page: one event per distinct subject on it. */
    public Mono<Void> viewedPage(String entityType, List<? extends Record> views, String purpose) {
        return write((actor, trace) -> events.viewedPage(entityType, views, purpose, actor, trace));
    }

    private Mono<Void> write(BiFunction<AuditActor, AuditTrace, List<AuditEvent>> build) {
        return actor().flatMap(actor -> Mono.deferContextual(context -> {
            List<OutboxEvent> rows;
            try (ContextSnapshot.Scope scope = SNAPSHOTS.setThreadLocalsFrom(context)) {
                Map<String, String> trace = traceContext.capture();
                rows = build.apply(actor, trace()).stream().map(event -> row(event, trace)).toList();
            }
            return writer.writeEvents(rows);
        }));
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

    /**
     * The request's recorded caller (with {@code X-Subject-Ref} applied, P51), else the authenticated
     * caller, else the job, else the service itself.
     */
    private Mono<AuditActor> actor() {
        return Mono.deferContextual(context -> context.<Caller>getOrEmpty(CallerContextFilter.CALLER_ATTRIBUTE)
                .map(caller -> Mono.just(AuditActor.of(caller)))
                .orElseGet(this::authenticatedActor));
    }

    private Mono<AuditActor> authenticatedActor() {
        return ReactiveSecurityContextHolder.getContext()
                .flatMap(context -> Mono.justOrEmpty(context.getAuthentication()))
                .filter(authentication -> authentication.isAuthenticated()
                        && !(authentication instanceof AnonymousAuthenticationToken))
                .map(authentication -> AuditActor.of(CallerArgumentResolver.callerOf(authentication)))
                .switchIfEmpty(Mono.deferContextual(context ->
                        Mono.just(AuditActor.system(context.getOrDefault(AuditJob.KEY, service)))));
    }

    /** Read with the Reactor context restored on this thread. */
    private AuditTrace trace() {
        Span span = tracer.currentSpan();
        return new AuditTrace(span == null ? null : span.context().traceId(), MDC.get(MDCKeys.CLIENT_REQUEST_ID));
    }
}

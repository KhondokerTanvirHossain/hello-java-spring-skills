package com.elioo.appointment.core.audit;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import com.elioo.appointment.core.util.Ids;

import tools.jackson.databind.json.JsonMapper;

/**
 * Builds the audit events of one service from its audit view records, the actor and the request
 * (spec §5.1). Time comes from the clock, truncated to microseconds (what {@code timestamptz} keeps). With a tenant
 * bound where the event is built (P51) the event carries it.
 */
public final class AuditEventFactory {

    private static final Pattern ENTITY_TYPE = Pattern.compile("[a-z][a-z0-9-]{0,39}");

    private final Clock clock;
    private final JsonMapper mapper;
    private final String service;
    private final String serviceVersion;
    private final Supplier<Optional<String>> tenant;

    /** A factory for a service without tenancy: no event carries a tenant. */
    public AuditEventFactory(Clock clock, JsonMapper mapper, String service, String serviceVersion) {
        this(clock, mapper, service, serviceVersion, Optional::empty);
    }

    /** @param tenant the tenant bound where the event is built (P51); empty without one */
    public AuditEventFactory(Clock clock, JsonMapper mapper, String service, String serviceVersion,
            Supplier<Optional<String>> tenant) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        if (service == null || service.isBlank() || serviceVersion == null || serviceVersion.isBlank()) {
            throw new IllegalArgumentException("service and serviceVersion are required");
        }
        this.service = service;
        this.serviceVersion = serviceVersion;
        this.tenant = Objects.requireNonNull(tenant, "tenant");
    }

    /** A write: the changed fields of {@code before} to {@code after} (either null on create or delete). */
    public AuditEvent changed(String entityType, UUID entityId, Record before, Record after, AuditAction action,
            AuditActor actor, AuditTrace trace) {
        checkType(entityType);
        Objects.requireNonNull(entityId, "entityId");
        Objects.requireNonNull(action, "action");
        Map<String, FieldChange> changes = AuditDiff.changes(before, after, mapper);
        UUID subject = AuditDiff.subjectOf(after != null ? after : before);
        return event(entityType, entityId, subject, action.name(), actor, trace, changes, null);
    }

    /** A sensitive read of one record. */
    public AuditEvent viewed(String entityType, UUID entityId, Record view, String purpose, AuditActor actor,
            AuditTrace trace) {
        checkType(entityType);
        Objects.requireNonNull(entityId, "entityId");
        Objects.requireNonNull(view, "view");
        AuditAction.of(purpose);
        return event(entityType, entityId, AuditDiff.subjectOf(view), AuditAction.VIEWED.name(), actor, trace, null,
                purpose);
    }

    /** A sensitive read of a page: one event per distinct subject (null subjects as one), no entity id. */
    public List<AuditEvent> viewedPage(String entityType, List<? extends Record> views, String purpose,
            AuditActor actor, AuditTrace trace) {
        checkType(entityType);
        AuditAction.of(purpose);
        Map<UUID, Boolean> subjects = new LinkedHashMap<>();
        for (Record view : views) {
            subjects.put(AuditDiff.subjectOf(view), Boolean.TRUE);
        }
        return subjects.keySet().stream()
                .map(subject -> event(entityType, null, subject, AuditAction.VIEWED.name(), actor, trace, null,
                        purpose))
                .toList();
    }

    private AuditEvent event(String entityType, UUID entityId, UUID subjectId, String action, AuditActor actor,
            AuditTrace trace, Map<String, FieldChange> changes, String purpose) {
        Objects.requireNonNull(actor, "actor");
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        String traceId = trace == null ? null : trace.traceId();
        String clientRequestId = trace == null ? null : trace.clientRequestId();
        return new AuditEvent(Ids.newId(), service, serviceVersion, entityType, entityId, subjectId, action,
                actor.id(), actor.type(), actor.roles(), now, traceId, clientRequestId, changes, purpose,
                tenant.get().orElse(null));
    }

    private static void checkType(String entityType) {
        if (entityType == null || !ENTITY_TYPE.matcher(entityType).matches()) {
            throw new IllegalArgumentException("entityType is lower-case kebab, [a-z][a-z0-9-]{0,39}");
        }
    }
}

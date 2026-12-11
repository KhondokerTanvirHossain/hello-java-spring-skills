package com.elioo.appointment.core.audit;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The audit event value on {@code <service>.audit.v1} (spec §5.1). {@code changes} and
 * {@code purpose} are null where they do not apply; {@code entityId} is null on a page view.
 * {@code tenantId} (P51) is the tenant whose transaction wrote the event, null for a service without tenancy; it is an
 * optional field of the v1 contract, so a consumer that does not know it is not broken (P50).
 */
public record AuditEvent(UUID auditId, String service, String serviceVersion, String entityType, UUID entityId,
        UUID subjectId, String action, String actor, AuditActorType actorType, List<String> actorRoles,
        Instant occurredAt, String traceId, String clientRequestId, Map<String, FieldChange> changes,
        String purpose, String tenantId) {

    /**
     * The Kafka key, so one entity's history stays in order: {@code entityType:entityId}; a page view
     * (no entity id) keys by {@code entityType:subjectId}, or the type alone with no subject. With a tenant the
     * key starts with it, {@code <tenantId>:}, so one tenant's history of an entity stays on one partition (P51).
     */
    public String key() {
        UUID id = entityId != null ? entityId : subjectId;
        String base = id == null ? entityType : entityType + ":" + id;
        return tenantId == null ? base : tenantId + ":" + base;
    }
}

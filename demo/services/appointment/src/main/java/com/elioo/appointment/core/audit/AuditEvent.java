package com.elioo.appointment.core.audit;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The audit event value on {@code <service>.audit.v1} (spec §5.1). {@code changes} and
 * {@code purpose} are null where they do not apply; {@code entityId} is null on a page view.
 */
public record AuditEvent(UUID auditId, String service, String serviceVersion, String entityType, UUID entityId,
        UUID subjectId, String action, String actor, AuditActorType actorType, List<String> actorRoles,
        Instant occurredAt, String traceId, String clientRequestId, Map<String, FieldChange> changes,
        String purpose) {

    /**
     * The Kafka key, so one entity's history stays in order: {@code entityType:entityId}; a page view
     * (no entity id) keys by {@code entityType:subjectId}, or the type alone with no subject.
     */
    public String key() {
        UUID id = entityId != null ? entityId : subjectId;
        return id == null ? entityType : entityType + ":" + id;
    }
}

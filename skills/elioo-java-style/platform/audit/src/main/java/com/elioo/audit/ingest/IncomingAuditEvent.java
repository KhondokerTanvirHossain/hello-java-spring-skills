package com.elioo.audit.ingest;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

/**
 * One audit event as a service recorded it (the kit's {@code <service>.audit.v1} value, spec §5.1),
 * read from a record and not yet stored.
 */
public record IncomingAuditEvent(UUID auditId, String service, String serviceVersion, String entityType, UUID entityId,
        UUID subjectId, String action, String actor, String actorType, List<String> actorRoles, Instant occurredAt,
        String traceId, String clientRequestId, JsonNode changes, String purpose) {
}

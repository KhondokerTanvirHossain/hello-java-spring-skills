package com.elioo.audit.chain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

/**
 * What one {@code audit_event} row's hash covers (GUIDE §17): every recorded field, under its column
 * name, in {@link CanonicalJson}. Not covered: {@code prev_hash}, which the hash chains to, and
 * {@code hash} itself. Times are already truncated to microseconds, as the row stores them.
 */
public record ChainRow(String stream, long seq, UUID auditId, String service, String serviceVersion, String entityType,
        UUID entityId, UUID subjectId, String action, String actor, String actorType, List<String> actorRoles,
        Instant occurredAt, Instant receivedAt, String traceId, String clientRequestId, JsonNode changes, String purpose) {
}

package com.elioo.audit.store;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

/**
 * One stored audit event as the console reads it (GUIDE §17). The chain's hashes stay in the table: the
 * console shows what happened, and the verifier checks the chain.
 *
 * @param stream   {@code <topic>:<partition>} or {@code console}
 * @param seq      the row's position in its stream
 * @param changes  {@code {field: {before, after}}}; an empty object for a read
 */
public record AuditRow(String stream, long seq, UUID auditId, String service, String serviceVersion,
        String entityType, UUID entityId, UUID subjectId, String action, String actor, String actorType,
        List<String> actorRoles, Instant occurredAt, String traceId, String clientRequestId, JsonNode changes,
        String purpose) {

    public AuditRow {
        actorRoles = actorRoles == null ? List.of() : List.copyOf(actorRoles);
    }

    /** The changes as before/after lines, for the page's table. */
    public List<ChangeLine> changeLines() {
        return ChangeLine.of(changes);
    }
}

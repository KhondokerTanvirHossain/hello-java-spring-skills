package com.elioo.flags.audit;

import java.time.Instant;
import java.util.UUID;

/** One row of the audit trail; {@code before} and {@code after} are JSON text, or null when there is none. */
public record AuditEvent(UUID id, Instant at, String actor, ActorType actorType, String action,
        TargetType targetType, String target, String before, String after, String traceId) {
}

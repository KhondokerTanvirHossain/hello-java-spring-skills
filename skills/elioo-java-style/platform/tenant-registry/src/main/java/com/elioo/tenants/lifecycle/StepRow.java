package com.elioo.tenants.lifecycle;

import java.time.Instant;

import tools.jackson.databind.JsonNode;

/** One row of {@code registry.tenant_step}. */
public record StepRow(String tenantId, Process process, String step, int position, StepState state, int attempt,
        Instant attemptStartedAt, Instant finishedAt, Instant waitingUntil, String waitingReason, String error,
        JsonNode detail) {
}

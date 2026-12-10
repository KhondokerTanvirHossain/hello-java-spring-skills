package com.elioo.tenants.lifecycle;

import java.time.Instant;

import tools.jackson.databind.JsonNode;

/**
 * What a step is told about this run: which attempt it is, when it started, and the detail it left the last time
 * (what it needs to resume), or null.
 */
public record StepRun(Process process, String step, int attempt, Instant attemptStartedAt, JsonNode detail) {
}

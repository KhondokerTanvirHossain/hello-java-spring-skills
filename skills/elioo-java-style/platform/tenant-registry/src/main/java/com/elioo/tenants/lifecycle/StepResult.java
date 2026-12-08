package com.elioo.tenants.lifecycle;

import java.time.Instant;

import tools.jackson.databind.JsonNode;

/** What a step did in one run. */
public sealed interface StepResult permits StepResult.Done, StepResult.Waiting, StepResult.Skipped {

    /** The step is finished; {@code detail} (an object, or null) is kept with it. */
    record Done(JsonNode detail) implements StepResult {
    }

    /** The step waits: the runner runs it again once {@code until} has passed, handing it {@code detail} back. */
    record Waiting(Instant until, String reason, JsonNode detail) implements StepResult {
    }

    /** The step has nothing to do for this tenant. */
    record Skipped(String reason) implements StepResult {
    }
}

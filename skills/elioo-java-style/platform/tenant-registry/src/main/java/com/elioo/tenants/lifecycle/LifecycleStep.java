package com.elioo.tenants.lifecycle;

import com.elioo.tenants.tenant.Tenant;

/**
 * One step of a process. A Spring bean; the runner finds it by {@code (process, name)}. A step is idempotent: the
 * runner can run it again after a crash, a retry or a wait, and the second run must leave the same result.
 */
public interface LifecycleStep {

    /** The step's name, as listed in {@link Processes}. */
    String name();

    Process process();

    /**
     * Does the step's work.
     *
     * @throws RuntimeException the step failed; the runner records {@link StepErrors#describe} of it, so the message
     *                          must not carry a secret
     */
    StepResult run(Tenant tenant, StepRun run);
}

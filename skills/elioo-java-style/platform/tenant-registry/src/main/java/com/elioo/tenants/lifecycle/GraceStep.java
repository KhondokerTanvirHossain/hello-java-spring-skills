package com.elioo.tenants.lifecycle;

import java.time.Clock;
import java.time.Instant;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.tenant.Tenant;

import tools.jackson.databind.json.JsonMapper;

/**
 * Offboarding step "grace" (R6): waits until removal is due, which is {@code offboardingStartedAt} plus the larger of the grace
 * period and the data retention, and never before the hand-over when an export is required. Nothing is removed before it is
 * done.
 */
public class GraceStep implements LifecycleStep {

    private final StepStore steps;
    private final RegistryProperties settings;
    private final Clock clock;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public GraceStep(StepStore steps, RegistryProperties settings, Clock clock) {
        this.steps = steps;
        this.settings = settings;
        this.clock = clock;
    }

    @Override
    public String name() {
        return "grace";
    }

    @Override
    public Process process() {
        return Process.OFFBOARD;
    }

    @Override
    public StepResult run(Tenant tenant, StepRun run) {
        Instant now = clock.instant();
        Instant due = tenant.offboarding().removalDue(tenant.offboardingStartedAt());
        if (now.isBefore(due)) {
            return new StepResult.Waiting(due, "waiting for the grace period until " + due, null);
        }
        boolean handOverMissing = tenant.offboarding().exportRequired() && tenant.handedOverAt() == null
                && !HandoverStep.exportSkipped(steps, tenant);
        if (handOverMissing) {
            return new StepResult.Waiting(now.plus(settings.stepPoll()), "waiting for hand-over", null);
        }
        return new StepResult.Done(mapper.createObjectNode().put("due", due.toString()));
    }
}

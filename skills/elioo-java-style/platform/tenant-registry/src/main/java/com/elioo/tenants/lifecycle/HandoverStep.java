package com.elioo.tenants.lifecycle;

import java.time.Clock;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.tenant.Tenant;

/**
 * Offboarding step "handover" (R6): waits for a platform admin to confirm that the export was handed over
 * ({@code POST /api/tenants/{id}/handover}, which sets the time and wakes the step). Without a required export, or with no
 * export taken, there is nothing to hand over.
 */
public class HandoverStep implements LifecycleStep {

    private final StepStore steps;
    private final RegistryProperties settings;
    private final Clock clock;

    public HandoverStep(StepStore steps, RegistryProperties settings, Clock clock) {
        this.steps = steps;
        this.settings = settings;
        this.clock = clock;
    }

    @Override
    public String name() {
        return "handover";
    }

    @Override
    public Process process() {
        return Process.OFFBOARD;
    }

    @Override
    public StepResult run(Tenant tenant, StepRun run) {
        if (!tenant.offboarding().exportRequired()) {
            return new StepResult.Skipped("export not required");
        }
        if (exportSkipped(steps, tenant)) {
            return new StepResult.Skipped("nothing was exported");
        }
        if (tenant.handedOverAt() != null) {
            return new StepResult.Done(null);
        }
        return new StepResult.Waiting(clock.instant().plus(settings.stepPoll()), "waiting for hand-over", null);
    }

    /** True when the tenant's export step found nothing to export. */
    static boolean exportSkipped(StepStore steps, Tenant tenant) {
        return steps.find(tenant.id(), Process.OFFBOARD, "export").map(row -> row.state() == StepState.SKIPPED).orElse(false);
    }
}

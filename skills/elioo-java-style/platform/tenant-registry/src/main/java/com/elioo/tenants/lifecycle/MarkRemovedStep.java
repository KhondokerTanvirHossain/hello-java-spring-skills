package com.elioo.tenants.lifecycle;

import com.elioo.tenants.tenant.Tenant;
import com.elioo.tenants.tenant.TenantChange;
import com.elioo.tenants.tenant.TenantStatus;

/**
 * Offboarding step "mark-removed" (R1): moves the tenant to {@code removed}, sets {@code removedAt} and publishes it. The record
 * stays as proof and is never tombstoned. A tenant that is removed already (a crash after the move) is left as it is.
 */
public class MarkRemovedStep implements LifecycleStep {

    static final String ACTOR = "system:registry";

    private final TenantChange change;

    public MarkRemovedStep(TenantChange change) {
        this.change = change;
    }

    @Override
    public String name() {
        return "mark-removed";
    }

    @Override
    public Process process() {
        return Process.OFFBOARD;
    }

    @Override
    public StepResult run(Tenant tenant, StepRun run) {
        if (tenant.status() != TenantStatus.REMOVED) {
            change.moveTo(tenant.id(), TenantStatus.REMOVED, null, ACTOR);
        }
        return new StepResult.Done(null);
    }
}

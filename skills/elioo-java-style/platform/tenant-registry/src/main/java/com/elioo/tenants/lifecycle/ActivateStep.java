package com.elioo.tenants.lifecycle;

import com.elioo.tenants.tenant.Tenant;
import com.elioo.tenants.tenant.TenantChange;
import com.elioo.tenants.tenant.TenantStatus;

/**
 * Provisioning step "activate" (T§5.6 step 5): moves the tenant to {@code active}, which publishes it as such. A tenant that
 * is active already (a crash after the move) is left as it is.
 */
public class ActivateStep implements LifecycleStep {

    static final String ACTOR = "system:registry";

    private final TenantChange change;

    public ActivateStep(TenantChange change) {
        this.change = change;
    }

    @Override
    public String name() {
        return "activate";
    }

    @Override
    public Process process() {
        return Process.PROVISION;
    }

    @Override
    public StepResult run(Tenant tenant, StepRun run) {
        if (tenant.status() != TenantStatus.ACTIVE) {
            change.moveTo(tenant.id(), TenantStatus.ACTIVE, null, ACTOR);
        }
        return new StepResult.Done(null);
    }
}

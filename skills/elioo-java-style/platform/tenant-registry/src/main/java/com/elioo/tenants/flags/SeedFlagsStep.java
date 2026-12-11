package com.elioo.tenants.flags;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.lifecycle.LifecycleStep;
import com.elioo.tenants.lifecycle.Process;
import com.elioo.tenants.lifecycle.StepResult;
import com.elioo.tenants.lifecycle.StepRun;
import com.elioo.tenants.tenant.Tenant;

/** Gives the new tenant its default route overrides on the flags server (T§5.6 step 4); a tenant without any default flags has nothing to seed. */
public class SeedFlagsStep implements LifecycleStep {

    private final FlagsClient flags;
    private final RegistryProperties settings;

    public SeedFlagsStep(FlagsClient flags, RegistryProperties settings) {
        this.flags = flags;
        this.settings = settings;
    }

    @Override
    public String name() {
        return "seed-flags";
    }

    @Override
    public Process process() {
        return Process.PROVISION;
    }

    @Override
    public StepResult run(Tenant tenant, StepRun run) {
        if (!flags.enabled()) {
            return new StepResult.Skipped("flags off");
        }
        if (settings.flags().defaults().isEmpty()) {
            return new StepResult.Skipped("no default flags");
        }
        flags.setOverrides(tenant.id(), settings.flags().defaults());
        return new StepResult.Done(null);
    }
}

package com.elioo.tenants.flags;

import com.elioo.tenants.lifecycle.LifecycleStep;
import com.elioo.tenants.lifecycle.Process;
import com.elioo.tenants.lifecycle.StepResult;
import com.elioo.tenants.lifecycle.StepRun;
import com.elioo.tenants.tenant.Tenant;

import tools.jackson.databind.json.JsonMapper;

/** Removes every route override of the tenant from the flags server (offboarding). A second run finds none left and removes none. */
public class DeleteFlagsStep implements LifecycleStep {

    private final FlagsClient flags;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public DeleteFlagsStep(FlagsClient flags) {
        this.flags = flags;
    }

    @Override
    public String name() {
        return "delete-flags";
    }

    @Override
    public Process process() {
        return Process.OFFBOARD;
    }

    @Override
    public StepResult run(Tenant tenant, StepRun run) {
        if (!flags.enabled()) {
            return new StepResult.Skipped("flags off");
        }
        int removed = flags.removeAll(tenant.id());
        return new StepResult.Done(mapper.createObjectNode().put("removed", removed));
    }
}

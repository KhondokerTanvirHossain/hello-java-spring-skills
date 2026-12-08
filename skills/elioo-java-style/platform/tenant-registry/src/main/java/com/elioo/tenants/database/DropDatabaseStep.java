package com.elioo.tenants.database;

import com.elioo.tenants.lifecycle.LifecycleStep;
import com.elioo.tenants.lifecycle.Process;
import com.elioo.tenants.lifecycle.StepResult;
import com.elioo.tenants.lifecycle.StepRun;
import com.elioo.tenants.tenant.Placement;
import com.elioo.tenants.tenant.Tenant;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Offboarding step "drop-database": removes the tenant's schema (with its data) and roles from each context database
 * it was placed in. What is already gone is skipped, so a second run does nothing.
 */
public class DropDatabaseStep implements LifecycleStep {

    private final DatabaseProvisioner provisioner;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public DropDatabaseStep(DatabaseProvisioner provisioner) {
        this.provisioner = provisioner;
    }

    @Override
    public String name() {
        return "drop-database";
    }

    @Override
    public Process process() {
        return Process.OFFBOARD;
    }

    @Override
    public StepResult run(Tenant tenant, StepRun run) {
        ObjectNode detail = mapper.createObjectNode();
        ArrayNode dropped = detail.putArray("contexts");
        for (var entry : tenant.placements().entrySet()) {
            Placement placement = entry.getValue();
            DatabaseStep.requireSchema(tenant, placement);
            provisioner.drop(placement.database(), tenant.id(), entry.getKey());
            dropped.add(entry.getKey());
        }
        return new StepResult.Done(detail);
    }
}

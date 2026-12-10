package com.elioo.tenants.database;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.config.RegistryProperties.Context;
import com.elioo.tenants.lifecycle.LifecycleStep;
import com.elioo.tenants.lifecycle.Process;
import com.elioo.tenants.lifecycle.StepFailedException;
import com.elioo.tenants.lifecycle.StepResult;
import com.elioo.tenants.lifecycle.StepRun;
import com.elioo.tenants.tenant.Placement;
import com.elioo.tenants.tenant.Slug;
import com.elioo.tenants.tenant.Tenant;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Provisioning step "database": for each placement of the tenant, its schema and roles in that context's database,
 * for each service the context lists. A second run changes nothing.
 */
public class DatabaseStep implements LifecycleStep {

    private final DatabaseProvisioner provisioner;
    private final RegistryProperties settings;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public DatabaseStep(DatabaseProvisioner provisioner, RegistryProperties settings) {
        this.provisioner = provisioner;
        this.settings = settings;
    }

    @Override
    public String name() {
        return "database";
    }

    @Override
    public Process process() {
        return Process.PROVISION;
    }

    @Override
    public StepResult run(Tenant tenant, StepRun run) {
        ObjectNode detail = mapper.createObjectNode();
        ArrayNode done = detail.putArray("contexts");
        for (var entry : tenant.placements().entrySet()) {
            String contextName = entry.getKey();
            Placement placement = entry.getValue();
            Context context = settings.contexts().get(contextName);
            if (context == null) {
                throw new StepFailedException("context '" + contextName + "' is not configured");
            }
            requireSchema(tenant, placement);
            provisioner.provision(placement.database(), tenant.id(), contextName, context.services());
            done.add(contextName);
        }
        return new StepResult.Done(detail);
    }

    /** The schema in the placement is the one {@link Slug} builds; a record that says otherwise is not provisioned. */
    static void requireSchema(Tenant tenant, Placement placement) {
        if (!Slug.schema(tenant.id()).equals(placement.schema())) {
            throw new StepFailedException("the placement of the tenant names a schema that is not the tenant's schema");
        }
    }
}

package com.elioo.tenants.identity;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.lifecycle.LifecycleStep;
import com.elioo.tenants.lifecycle.Process;
import com.elioo.tenants.lifecycle.StepResult;
import com.elioo.tenants.lifecycle.StepRun;
import com.elioo.tenants.tenant.Tenant;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Removes the tenant's identity (offboarding). A realm goes whole, with its users and its API client. An organization
 * goes, and then every former member who belongs to no other organization, because a person belongs to the tenant (R14).
 * An API client in the shared realm goes too. Every call is idempotent, so a crash or a retry finishes the work.
 *
 * <p>The members are looked at before the organization is deleted, one at a time: a member who belongs to this
 * organization only is deleted, and then the organization. A crash between the two leaves the organization with the members
 * still to delete, so the next run finds them; deleting the organization first would lose the list.
 */
public class DeleteIdentityStep implements LifecycleStep {

    private final KeycloakAdmin admin;
    private final RegistryProperties settings;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public DeleteIdentityStep(KeycloakAdmin admin, RegistryProperties settings) {
        this.admin = admin;
        this.settings = settings;
    }

    @Override
    public String name() {
        return "delete-identity";
    }

    @Override
    public Process process() {
        return Process.OFFBOARD;
    }

    @Override
    public StepResult run(Tenant tenant, StepRun run) {
        String shared = settings.keycloak().sharedRealm();
        int usersDeleted = 0;
        if (tenant.identity().realm() != null) {
            admin.deleteRealm(tenant.identity().realm());
        } else {
            String organizationId = tenant.identity().organizationId();
            if (organizationId != null) {
                for (String member : admin.organizationMembers(shared, organizationId)) {
                    if (admin.organizationsOf(shared, member) <= 1) {
                        admin.deleteUser(shared, member);
                        usersDeleted++;
                    }
                }
                admin.deleteOrganization(shared, organizationId);
            }
            if (!tenant.identity().clientIds().isEmpty()) {
                tenant.identity().clientIds().forEach(clientId -> admin.deleteClient(shared, clientId));
            }
        }
        ObjectNode detail = mapper.createObjectNode().put("usersDeleted", usersDeleted);
        return new StepResult.Done(detail);
    }
}

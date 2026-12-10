package com.elioo.tenants.identity;

import java.util.Optional;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.lifecycle.LifecycleStep;
import com.elioo.tenants.lifecycle.Process;
import com.elioo.tenants.lifecycle.StepResult;
import com.elioo.tenants.lifecycle.StepRun;
import com.elioo.tenants.tenant.Tenant;
import com.elioo.tenants.tenant.TenantMode;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Removes the tenant's identity (offboarding), found by the tenant's slug and modes, whatever the record holds. A realm goes
 * whole, with its users and its API client. An organization goes, and then every former member who belongs to no other
 * organization, because a person belongs to the tenant (R14), but only a member the registry created
 * ({@link KeycloakAdmin#CREATED_BY}): a user that existed before (a person of the platform, of another system) is kept and
 * counted. An API client in the shared realm goes too. Every call is idempotent, so a crash or a retry finishes the work.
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
        // The targets come from the slug and the modes, not from the record: the identity step writes the record last, so a
        // step that failed halfway left a realm, an organization or a client the record does not name.
        String shared = settings.keycloak().sharedRealm();
        int usersDeleted = 0;
        int usersKept = 0;
        if (tenant.modes().contains(TenantMode.REALM)) {
            admin.deleteRealm(settings.keycloak().realmPrefix() + tenant.id());
        } else {
            if (tenant.modes().contains(TenantMode.ORGANIZATION)) {
                String recorded = tenant.identity().organizationId();
                Optional<String> organizationId = recorded != null ? Optional.of(recorded) : admin.organizationByAlias(shared, tenant.id());
                if (organizationId.isPresent()) {
                    for (String member : admin.organizationMembers(shared, organizationId.get())) {
                        if (admin.organizationsOf(shared, member) > 1) {
                            continue;
                        }
                        if (admin.createdByRegistry(shared, member)) {
                            admin.deleteUser(shared, member);
                            usersDeleted++;
                        } else {
                            usersKept++;
                        }
                    }
                    admin.deleteOrganization(shared, organizationId.get());
                }
            }
            if (tenant.modes().contains(TenantMode.API_CLIENT)) {
                admin.deleteClient(shared, "api-" + tenant.id());
            }
        }
        ObjectNode detail = mapper.createObjectNode().put("usersDeleted", usersDeleted).put("usersKept", usersKept);
        return new StepResult.Done(detail);
    }
}

package com.elioo.tenants.identity;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.lifecycle.LifecycleStep;
import com.elioo.tenants.lifecycle.Process;
import com.elioo.tenants.lifecycle.StepFailedException;
import com.elioo.tenants.lifecycle.StepResult;
import com.elioo.tenants.lifecycle.StepRun;
import com.elioo.tenants.tenant.Tenant;
import com.elioo.tenants.tenant.TenantMode;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Creates the tenant's first admin (T§5.6 step 4): in the tenant's realm, or in the shared realm as a member of its
 * organization. The user must change the password at first sign-in; the registry hands a temporary one over on request
 * ({@link Credentials}) and never keeps it. An API-client-only tenant has no first admin. The user's id and realm go in
 * the step's detail, which is where {@link Credentials} finds them.
 */
public class SeedAdminStep implements LifecycleStep {

    private final KeycloakAdmin admin;
    private final RegistryProperties settings;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public SeedAdminStep(KeycloakAdmin admin, RegistryProperties settings) {
        this.admin = admin;
        this.settings = settings;
    }

    @Override
    public String name() {
        return "seed-admin";
    }

    @Override
    public Process process() {
        return Process.PROVISION;
    }

    @Override
    public StepResult run(Tenant tenant, StepRun run) {
        boolean realmMode = tenant.modes().contains(TenantMode.REALM);
        boolean organizationMode = tenant.modes().contains(TenantMode.ORGANIZATION);
        if (!realmMode && !organizationMode) {
            return new StepResult.Skipped("an API-client-only tenant has no first admin");
        }
        if (tenant.firstAdmin() == null) {
            throw new StepFailedException("the tenant has no first admin");
        }
        String realm = realmMode ? tenant.identity().realm() : settings.keycloak().sharedRealm();
        if (realm == null || (organizationMode && tenant.identity().organizationId() == null)) {
            throw new StepFailedException("the identity step has not run");
        }
        String role = settings.keycloak().firstAdminRole();
        String userId = admin.ensureUser(realm, tenant.firstAdmin().username(), tenant.firstAdmin().email(), role);
        if (organizationMode) {
            admin.addMember(realm, tenant.identity().organizationId(), userId);
        }
        ObjectNode detail = mapper.createObjectNode().put("userId", userId).put("realm", realm);
        return new StepResult.Done(detail);
    }
}

package com.elioo.tenants.identity;

import java.util.ArrayList;
import java.util.List;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.config.RegistryProperties.Keycloak;
import com.elioo.tenants.lifecycle.LifecycleStep;
import com.elioo.tenants.lifecycle.Process;
import com.elioo.tenants.lifecycle.StepFailedException;
import com.elioo.tenants.lifecycle.StepResult;
import com.elioo.tenants.lifecycle.StepRun;
import com.elioo.tenants.tenant.Identity;
import com.elioo.tenants.tenant.Tenant;
import com.elioo.tenants.tenant.TenantMode;
import com.elioo.tenants.tenant.TenantStore;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Creates the tenant's identity at the identity provider (T§5.6 step 1, R9), then writes it into the record without
 * publishing it. Every call finds what exists and finishes, so a crash anywhere in it, or a retry, never fails with
 * "already exists": the overlay reports {@code 0 changes}, an existing organization answers its id, a secret is set to
 * the same value.
 *
 * <ul>
 *   <li>{@code realm}: the overlay in {@code t-<slug>} with {@code --create-realm} and one gateway origin per host; the
 *       shared secrets of the gateway and audit console clients; with {@code api-client} too, the overlay again with
 *       {@code --api-client <slug>};
 *   <li>{@code organization}: the organization in the shared realm;
 *   <li>{@code api-client} (alone or with {@code organization}): the overlay on the shared realm with
 *       {@code --api-client <slug>}.
 * </ul>
 */
public class IdentityStep implements LifecycleStep {

    private static final String SHARED_REALM = "shared-realm";

    private final OverlayRunner overlay;
    private final KeycloakAdmin admin;
    private final TenantStore tenants;
    private final RegistryProperties settings;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public IdentityStep(OverlayRunner overlay, KeycloakAdmin admin, TenantStore tenants, RegistryProperties settings) {
        this.overlay = overlay;
        this.admin = admin;
        this.tenants = tenants;
        this.settings = settings;
    }

    @Override
    public String name() {
        return "identity";
    }

    @Override
    public Process process() {
        return Process.PROVISION;
    }

    @Override
    public StepResult run(Tenant tenant, StepRun run) {
        Keycloak keycloak = settings.keycloak();
        String id = tenant.id();
        boolean apiClient = tenant.modes().contains(TenantMode.API_CLIENT);
        int changes = 0;
        String realm = null;
        String organizationId = null;
        if (tenant.modes().contains(TenantMode.REALM)) {
            realm = keycloak.realmPrefix() + id;
            changes += overlay.run(tenantRealmRequest(tenant, realm, true, null)).changes();
            setSharedSecrets(realm);
            if (apiClient) {
                changes += overlay.run(tenantRealmRequest(tenant, realm, false, id)).changes();
            }
        } else {
            if (tenant.modes().contains(TenantMode.ORGANIZATION)) {
                organizationId = admin.ensureOrganization(keycloak.sharedRealm(), id, tenant.name(),
                        id + "." + keycloak.organizationDomainSuffix());
            }
            if (apiClient) {
                changes += overlay.run(new OverlayRequest(keycloak.sharedRealm(), SHARED_REALM, id, false, id,
                        keycloak.apiClientRoles(), authOf(tenant), jwksOf(tenant), List.of())).changes();
            }
        }
        Identity identity = new Identity(realm, organizationId, apiClient ? List.of("api-" + id) : List.of());
        if (!identity.equals(tenant.identity())) {
            tenants.update(id, current -> current.withIdentity(identity));
        }
        ObjectNode detail = mapper.createObjectNode().put("overlayChanges", changes);
        if (realm != null) {
            detail.put("realm", realm);
        }
        if (organizationId != null) {
            detail.put("organizationId", organizationId);
        }
        return new StepResult.Done(detail);
    }

    private OverlayRequest tenantRealmRequest(Tenant tenant, String realm, boolean create, String apiClientSlug) {
        return new OverlayRequest(realm, "tenant-realm", tenant.id(), create, apiClientSlug,
                apiClientSlug == null ? null : settings.keycloak().apiClientRoles(), authOf(tenant), jwksOf(tenant),
                originsOf(tenant));
    }

    /** One origin per host of the tenant: {@code keycloak.gateway-origin} with {@code {host}} replaced. */
    static List<String> originsOf(Tenant tenant, Keycloak keycloak) {
        List<String> origins = new ArrayList<>();
        tenant.hosts().forEach(host -> origins.add(keycloak.gatewayOrigin().replace("{host}", host)));
        return origins;
    }

    private List<String> originsOf(Tenant tenant) {
        return originsOf(tenant, settings.keycloak());
    }

    private static String authOf(Tenant tenant) {
        return tenant.apiClient() == null ? null : tenant.apiClient().auth();
    }

    private static String jwksOf(Tenant tenant) {
        return tenant.apiClient() == null ? null : tenant.apiClient().jwksUrl();
    }

    /** The gateway client, and the audit console's when its secret is configured, get the system's one secret each. */
    private void setSharedSecrets(String realm) {
        Keycloak keycloak = settings.keycloak();
        if (keycloak.gatewayClientSecret() == null || keycloak.gatewayClientSecret().isEmpty()) {
            throw new StepFailedException("the gateway client secret is not configured");
        }
        String gateway = overlay.systemValue("GATEWAY_CLIENT_ID");
        if (gateway == null) {
            throw new StepFailedException("the system's overlay env file has no GATEWAY_CLIENT_ID");
        }
        admin.setClientSecret(realm, gateway, keycloak.gatewayClientSecret());
        String auditConsole = overlay.systemValue("AUDIT_CONSOLE_CLIENT_ID");
        if (auditConsole != null && keycloak.auditConsoleClientSecret() != null && !keycloak.auditConsoleClientSecret().isEmpty()) {
            admin.setClientSecret(realm, auditConsole, keycloak.auditConsoleClientSecret());
        }
    }
}

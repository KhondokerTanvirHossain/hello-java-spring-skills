package com.elioo.tenants.identity;

import java.util.List;
import java.util.Map;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.lifecycle.StepErrors;
import com.elioo.tenants.lifecycle.StepFailedException;
import com.elioo.tenants.tenant.HostsChanged;
import com.elioo.tenants.tenant.Tenant;
import com.elioo.tenants.tenant.TenantHistory;
import com.elioo.tenants.tenant.TenantMode;

import lombok.extern.slf4j.Slf4j;

/**
 * Tells the tenant's realm the new hosts after a change of them: the overlay runs again with one gateway origin per host
 * (T§5.6), which adds the new hosts' redirect URIs, post-logout URIs and web origins. The overlay never removes one, so
 * the sync then takes a removed host's three entries off the gateway client itself
 * ({@link KeycloakAdmin#removeStaleGatewayOrigins}): a host the tenant gave up is no longer a valid post-logout redirect
 * or CORS origin of its realm. It acts on a realm tenant whose identity step is done (its realm is in the record); before
 * that the identity step uses the hosts as they are then. The outcome goes to the tenant's history (with the entries
 * removed); a failure is a WARN, a history row and the returned description, never an exception, because the change
 * itself is stored already, and the next change of hosts runs both again.
 */
@Slf4j
public class RealmHostsSync implements HostsChanged {

    private static final String ACTOR = "registry";

    private final OverlayRunner overlay;
    private final KeycloakAdmin admin;
    private final TenantHistory history;
    private final RegistryProperties settings;

    public RealmHostsSync(OverlayRunner overlay, KeycloakAdmin admin, TenantHistory history, RegistryProperties settings) {
        this.overlay = overlay;
        this.admin = admin;
        this.history = history;
        this.settings = settings;
    }

    @Override
    public String run(Tenant tenant) {
        String realm = tenant.identity().realm();
        if (realm == null || !tenant.modes().contains(TenantMode.REALM)) {
            return null;
        }
        List<String> origins = IdentityStep.originsOf(tenant, settings.keycloak());
        try {
            OverlayResult result = overlay.run(new OverlayRequest(realm, "tenant-realm", tenant.id(), false, null, null, null, null, origins));
            String gateway = overlay.systemValue("GATEWAY_CLIENT_ID");
            if (gateway == null) {
                throw new StepFailedException("the system's overlay env file has no GATEWAY_CLIENT_ID");
            }
            List<String> removed = admin.removeStaleGatewayOrigins(realm, gateway, settings.keycloak().gatewayOrigin(), tenant.id(),
                    tenant.hosts());
            history.record(tenant.id(), ACTOR, "hosts-synced", Map.of("hosts", tenant.hosts(), "overlayChanges", result.changes(),
                    "removed", removed));
            return null;
        } catch (RuntimeException e) {
            String error = StepErrors.describe(e);
            log.warn("The hosts of tenant {} could not be sent to its realm: {}", tenant.id(), error);
            history.record(tenant.id(), ACTOR, "hosts-sync-failed", Map.of("error", error));
            return error;
        }
    }
}

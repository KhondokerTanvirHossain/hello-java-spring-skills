package com.elioo.tenants.identity;

import java.util.List;
import java.util.Map;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.lifecycle.StepErrors;
import com.elioo.tenants.tenant.HostsChanged;
import com.elioo.tenants.tenant.Tenant;
import com.elioo.tenants.tenant.TenantHistory;
import com.elioo.tenants.tenant.TenantMode;

import lombok.extern.slf4j.Slf4j;

/**
 * Tells the tenant's realm the new hosts after a change of them: the overlay runs again with one gateway origin per host
 * (T§5.6). Redirect URIs are only added, so a removed host's URIs stay until the realm is deleted. It acts on a realm
 * tenant whose identity step is done (its realm is in the record); before that the identity step uses the hosts as they
 * are then. The outcome goes to the tenant's history; a failure is a WARN, a history row and the returned description, never an exception, because
 * the change itself is stored already.
 */
@Slf4j
public class RealmHostsSync implements HostsChanged {

    private static final String ACTOR = "registry";

    private final OverlayRunner overlay;
    private final TenantHistory history;
    private final RegistryProperties settings;

    public RealmHostsSync(OverlayRunner overlay, TenantHistory history, RegistryProperties settings) {
        this.overlay = overlay;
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
            history.record(tenant.id(), ACTOR, "hosts-synced", Map.of("hosts", tenant.hosts(), "overlayChanges", result.changes()));
            return null;
        } catch (RuntimeException e) {
            String error = StepErrors.describe(e);
            log.warn("The hosts of tenant {} could not be sent to its realm: {}", tenant.id(), error);
            history.record(tenant.id(), ACTOR, "hosts-sync-failed", Map.of("error", error));
            return error;
        }
    }
}

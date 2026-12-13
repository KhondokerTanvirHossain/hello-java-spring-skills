package com.elioo.tenants.identity;

import java.util.Map;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.core.util.exception.AppException;
import com.elioo.tenants.core.validation.ErrorCode;
import com.elioo.tenants.lifecycle.Process;
import com.elioo.tenants.lifecycle.StepFailedException;
import com.elioo.tenants.lifecycle.StepRow;
import com.elioo.tenants.lifecycle.StepState;
import com.elioo.tenants.lifecycle.StepStore;
import com.elioo.tenants.tenant.Tenant;
import com.elioo.tenants.tenant.TenantHistory;
import com.elioo.tenants.tenant.TenantMode;
import com.elioo.tenants.tenant.TenantStatus;
import com.elioo.tenants.tenant.TenantStore;

/**
 * Hands a tenant its credentials over (T§5.6): a new API client secret and a new temporary password for the first admin.
 * Each is made at the identity provider, returned to the caller once, and never stored, logged or written to the history,
 * which records only that it happened and by whom.
 */
public class Credentials {

    private static final String SECRET_AUTH = "client-secret";

    private final TenantStore tenants;
    private final StepStore steps;
    private final TenantHistory history;
    private final KeycloakAdmin admin;
    private final RegistryProperties settings;

    public Credentials(TenantStore tenants, StepStore steps, TenantHistory history, KeycloakAdmin admin, RegistryProperties settings) {
        this.tenants = tenants;
        this.steps = steps;
        this.history = history;
        this.admin = admin;
        this.settings = settings;
    }

    /**
     * Gives the tenant's API client a new secret and returns it; the old one stops working.
     *
     * @param actor who asked, for the history
     * @throws AppException {@code NOT_FOUND}; {@code CONFLICT} when the tenant is not in api-client mode with a client
     *                      secret, has no client yet, or is leaving; {@code DOWNSTREAM_UNAVAILABLE} when Keycloak fails
     */
    public String issueApiClientSecret(String tenantId, String actor) {
        Tenant tenant = tenants.get(tenantId);
        if (!tenant.modes().contains(TenantMode.API_CLIENT) || tenant.apiClient() == null || !SECRET_AUTH.equals(tenant.apiClient().auth())) {
            throw conflict(tenantId, "has no API client with a client secret");
        }
        requireLive(tenant);
        if (tenant.identity().clientIds().isEmpty()) {
            throw conflict(tenantId, "has no API client yet");
        }
        String clientId = tenant.identity().clientIds().get(0);
        String realm = tenant.identity().realm() != null ? tenant.identity().realm() : settings.keycloak().sharedRealm();
        String secret = viaKeycloak(() -> admin.rotateClientSecret(realm, clientId));
        history.record(tenantId, actor, "CREDENTIAL_ISSUED", Map.of("clientId", clientId, "realm", realm));
        return secret;
    }

    /**
     * Gives the first admin a new temporary password and returns it; the admin must change it at the next sign-in.
     *
     * @param actor who asked, for the history
     * @throws AppException {@code NOT_FOUND}; {@code CONFLICT} when the seed-admin step is not done, the tenant is
     *                      leaving, the first admin is a user the registry did not create ({@link KeycloakAdmin#CREATED_BY}),
     *                      or is a member of another tenant's organization too; {@code DOWNSTREAM_UNAVAILABLE} when Keycloak
     *                      fails
     */
    public String resetFirstAdminPassword(String tenantId, String actor) {
        Tenant tenant = tenants.get(tenantId);
        requireLive(tenant);
        StepRow seed = seedAdmin(tenantId);
        String realm = seed.detail().get("realm").asString();
        String userId = seed.detail().get("userId").asString();
        if (!viaKeycloak(() -> admin.createdByRegistry(realm, userId))) {
            // A user that existed before the tenant (a platform account, a person of another system) is not the registry's
            // to hand a password for.
            throw conflict(tenantId, "first admin was not created by the registry; their password is not reset here");
        }
        if (!tenant.modes().contains(TenantMode.REALM) && viaKeycloak(() -> admin.organizationsOf(realm, userId)) > 1) {
            // A person in another tenant's organization too holds credentials for it already; this tenant may not reset them.
            throw conflict(tenantId, "first admin belongs to another tenant's organization as well; their password is not reset here");
        }
        String password = viaKeycloak(() -> admin.resetTemporaryPassword(realm, userId));
        history.record(tenantId, actor, "FIRST_ADMIN_PASSWORD_RESET", Map.of("username", tenant.firstAdmin().username()));
        return password;
    }

    /**
     * The first admin's username at the identity provider, for the answer that carries the password: the tenant's
     * first-admin username, or another one when seed-admin matched an existing user by email.
     */
    public String firstAdminUsername(String tenantId) {
        Tenant tenant = tenants.get(tenantId);
        if (tenant.firstAdmin() == null) {
            throw conflict(tenantId, "has no first admin");
        }
        StepRow seed = seedAdmin(tenantId);
        return viaKeycloak(() -> admin.usernameOf(seed.detail().get("realm").asString(), seed.detail().get("userId").asString()));
    }

    private StepRow seedAdmin(String tenantId) {
        return steps.of(tenantId).stream()
                .filter(row -> row.process() == Process.PROVISION && "seed-admin".equals(row.step()) && row.state() == StepState.DONE
                        && row.detail() != null && row.detail().hasNonNull("userId"))
                .findFirst().orElseThrow(() -> conflict(tenantId, "has no first admin yet"));
    }

    private static void requireLive(Tenant tenant) {
        if (tenant.status() == TenantStatus.OFFBOARDING || tenant.status() == TenantStatus.REMOVED) {
            throw conflict(tenant.id(), "is " + tenant.status().json());
        }
    }

    private static AppException conflict(String tenantId, String what) {
        return new AppException(ErrorCode.CONFLICT, "tenant " + tenantId + " " + what);
    }

    private static <T> T viaKeycloak(java.util.function.Supplier<T> call) {
        try {
            return call.get();
        } catch (StepFailedException e) {
            throw new AppException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "identity provider: " + e.reason(), e);
        }
    }
}

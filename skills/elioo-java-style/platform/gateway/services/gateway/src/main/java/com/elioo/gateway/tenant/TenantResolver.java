package com.elioo.gateway.tenant;

import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import com.elioo.gateway.auth.TokenClaims;
import com.elioo.gateway.auth.keycloak.KeycloakEndpoints;
import com.elioo.gateway.core.validation.ErrorCode;

/**
 * Turns (route group, introspected claims, host tenant) into a decision. Pure: no I/O, no clock, no metrics.
 * The first rule that applies decides; the {@code reason} of a refusal is the fixed word the caller counts.
 */
public final class TenantResolver {

    private static final Pattern SLUG = Pattern.compile("[a-z][a-z0-9-]{1,30}");
    private static final String REALMS = "/realms/";
    private static final Duration RETRY = Duration.ofSeconds(5);

    private final TenantDirectory directory;
    private final String sharedRealm;
    private final KeycloakEndpoints shared;

    public TenantResolver(TenantDirectory directory, String sharedRealm, KeycloakEndpoints shared) {
        this.directory = directory;
        this.sharedRealm = sharedRealm;
        this.shared = shared;
    }

    public TenantDecision resolve(RouteGroup group, TokenClaims claims, Optional<TenantRecord> hostTenant) {
        if (group.platform()) {
            throw new IllegalArgumentException("A platform group has no tenant to resolve");
        }
        if (!directory.caughtUp()) {
            return refuse(ErrorCode.TENANT_NOT_READY, RETRY, "not-ready");
        }
        Optional<TenantMode> mode = TenantMode.fromWire(claims.tenantMode());
        if (mode.isEmpty()) {
            return refuse(ErrorCode.AUTH_REQUIRED, null, "no-mode");
        }
        String tenantId = claims.tenantId();
        if (tenantId == null || !SLUG.matcher(tenantId).matches()) {
            return refuse(ErrorCode.AUTH_REQUIRED, null, "no-tenant");
        }
        String realm = realmOf(claims.issuer());
        Optional<TenantRecord> found = find(mode.get(), realm, claims);
        if (found.isEmpty()) {
            // A removed tenant is in no identity index; tell it from an unknown one by its slug and identity.
            boolean removed = directory.bySlug(tenantId)
                    .filter(r -> r.status() == TenantStatus.REMOVED)
                    .filter(r -> owns(r, mode.get(), realm, claims)).isPresent();
            return removed ? refuse(ErrorCode.AUTH_REQUIRED, null, "removed")
                    : refuse(ErrorCode.AUTH_REQUIRED, null, "unknown-tenant");
        }
        TenantRecord tenant = found.get();
        if (!tenant.id().equals(tenantId)) {
            return refuse(ErrorCode.AUTH_REQUIRED, null, "tenant-mismatch");
        }
        switch (tenant.status()) {
            case REMOVED:
                return refuse(ErrorCode.AUTH_REQUIRED, null, "removed");
            case PROVISIONING:
                return refuse(ErrorCode.TENANT_NOT_READY, RETRY, "provisioning");
            case SUSPENDED, OFFBOARDING:
                return refuse(ErrorCode.TENANT_SUSPENDED, null, "suspended");
            default:
                break;
        }
        if (hostTenant.isPresent() && !hostTenant.get().id().equals(tenant.id())) {
            return refuse(ErrorCode.AUTH_REQUIRED, null, "host-mismatch");
        }
        if (group.mode() != mode.get() || !tenant.modes().contains(group.mode())) {
            return refuse(ErrorCode.TENANT_MODE_MISMATCH, null, "mode");
        }
        return new TenantDecision.Pass(tenant, mode.get() == TenantMode.API_CLIENT);
    }

    private Optional<TenantRecord> find(TenantMode mode, String realm, TokenClaims claims) {
        return switch (mode) {
            case REALM -> isShared(realm) ? Optional.empty() : directory.byRealm(realm);
            case ORGANIZATION -> {
                Set<String> organizations = claims.organizations();
                yield sharedRealm.equals(realm) && organizations.size() == 1
                        ? directory.byOrganization(organizations.iterator().next()) : Optional.empty();
            }
            case API_CLIENT -> {
                String client = claims.clientId();
                if (realm == null || client == null) {
                    yield Optional.empty();
                }
                yield isShared(realm) ? directory.byClient(client)
                        : directory.byRealm(realm).filter(r -> r.identity().clientIds().contains(client));
            }
        };
    }

    /** True when the record's identity is the one the token presents, by the token's mode. */
    private boolean owns(TenantRecord record, TenantMode mode, String realm, TokenClaims claims) {
        TenantRecord.Identity identity = record.identity();
        return switch (mode) {
            case REALM -> realm != null && !isShared(realm) && realm.equals(identity.realm());
            case ORGANIZATION -> sharedRealm.equals(realm) && claims.organizations().size() == 1
                    && identity.organizationId() != null
                    && claims.organizations().contains(identity.organizationId());
            case API_CLIENT -> realm != null && claims.clientId() != null
                    && (sharedRealm.equals(realm) || realm.equals(identity.realm()))
                    && identity.clientIds() != null && identity.clientIds().contains(claims.clientId());
        };
    }

    /** The shared realm is never a tenant realm, whatever a registry record says its realm is. */
    private boolean isShared(String realm) {
        return sharedRealm.equals(realm);
    }

    /** The realm the answer's issuer names: the shared one, or a realm whose issuer on the same Keycloak it is. */
    private String realmOf(String issuer) {
        if (issuer == null) {
            return null;
        }
        if (issuer.equals(shared.publicIssuer().toString())) {
            return sharedRealm;
        }
        int at = issuer.lastIndexOf(REALMS);
        if (at < 0) {
            return null;
        }
        String candidate = issuer.substring(at + REALMS.length());
        if (candidate.isEmpty() || candidate.indexOf('/') >= 0) {
            return null;
        }
        try {
            return issuer.equals(shared.forRealm(candidate).publicIssuer().toString()) ? candidate : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static TenantDecision.Refuse refuse(ErrorCode code, Duration retryAfter, String reason) {
        return new TenantDecision.Refuse(code, retryAfter, reason);
    }
}

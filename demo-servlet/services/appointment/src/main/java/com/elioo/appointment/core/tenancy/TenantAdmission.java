package com.elioo.appointment.core.tenancy;

import java.util.Optional;

import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.validation.ErrorCode;

/**
 * Whether a service serves a caller's tenant (P51, R3, R5): the decision of the tenant admission filter, free of any
 * request type, so every outcome is a plain unit test. It reads the caller, the token's {@code tenant_mode} claim and
 * issuer, and the {@link TenantDirectory}. The tenant claim is checked against the issuer in every mode (T§5.2): a
 * token from a tenant realm under {@code elioo.tenancy.issuer-base} speaks for that realm's tenant only, and the shared
 * issuer never mints a realm-mode token.
 */
public final class TenantAdmission {

    private static final String REALMS = "/realms/";

    private final TenantDirectory directory;
    private final TenancyProperties properties;
    private final String issuerBase;
    private final String sharedIssuer;

    /**
     * @param sharedIssuer {@code spring.security.oauth2.resourceserver.jwt.issuer-uri}; none when blank
     */
    public TenantAdmission(TenantDirectory directory, TenancyProperties properties, String sharedIssuer) {
        this.directory = directory;
        this.properties = properties;
        this.issuerBase = TenantIssuers.normalisedBase(properties.issuerBase());
        this.sharedIssuer = sharedIssuer == null || sharedIssuer.isBlank() ? null : sharedIssuer;
    }

    /**
     * The refusal for this caller, or empty when its tenant is admitted. The first of these that applies wins:
     * a service token (R5) or no tenant is {@code AUTH_REQUIRED}; any tenant, while the directory has not been read to
     * the end of {@code platform.tenant.v1} once ({@link TenantDirectory#caughtUp()}), is {@code TENANT_NOT_READY}: a
     * record held as {@code active} may be one whose {@code suspended} or {@code removed} record is still to come
     * (readiness keeps traffic away until then; this holds for a request that comes anyway); a tenant the directory
     * does not hold is {@code TENANT_NOT_READY} (R3); {@code removed} is {@code AUTH_REQUIRED}; {@code suspended} and {@code offboarding}
     * are {@code TENANT_SUSPENDED}; {@code provisioning} is {@code TENANT_NOT_READY}; a mode the tenant does not use
     * (or a token that names none) is {@code TENANT_MODE_MISMATCH}; a token from a realm under {@code elioo.tenancy.issuer-base}
     * that is not the tenant's own, in any mode, is {@code AUTH_REQUIRED}; mode {@code realm} from the shared issuer, or with an
     * issuer that names no realm, or not the tenant's own (a tenant with no realm has none), is {@code AUTH_REQUIRED}; a tenant
     * with no placement for this service's context is
     * {@code TENANT_NOT_READY}, except with {@code isolation=rls}, where a service places no tenant (R20).
     *
     * @param caller       the request's caller; {@code null} for an anonymous request
     * @param tenantMode   the token's {@code tenant_mode} claim, as sent
     * @param issuer       the token's issuer
     * @param serviceToken whether the token holds {@code elioo.security.service-role} (P42)
     */
    public Optional<ErrorCode> check(Caller caller, String tenantMode, String issuer, boolean serviceToken) {
        if (serviceToken || caller == null || !caller.hasTenant()) {
            return Optional.of(ErrorCode.AUTH_REQUIRED);
        }
        if (!directory.caughtUp()) {
            return Optional.of(ErrorCode.TENANT_NOT_READY);
        }
        Optional<TenantRecord> found = directory.find(caller.tenantId());
        if (found.isEmpty()) {
            return Optional.of(ErrorCode.TENANT_NOT_READY);
        }
        TenantRecord tenant = found.get();
        Optional<ErrorCode> byStatus = switch (tenant.status()) {
            case REMOVED -> Optional.of(ErrorCode.AUTH_REQUIRED);
            case SUSPENDED, OFFBOARDING -> Optional.of(ErrorCode.TENANT_SUSPENDED);
            case PROVISIONING -> Optional.of(ErrorCode.TENANT_NOT_READY);
            case ACTIVE -> Optional.empty();
        };
        if (byStatus.isPresent()) {
            return byStatus;
        }
        Optional<TenantMode> mode = modeOf(tenantMode);
        if (mode.isEmpty() || !tenant.modes().contains(mode.get())) {
            return Optional.of(ErrorCode.TENANT_MODE_MISMATCH);
        }
        if (!issuerSpeaksFor(tenant, mode.get(), issuer)) {
            return Optional.of(ErrorCode.AUTH_REQUIRED);
        }
        if (properties.placesTenants() && tenant.placementFor(properties.context()).isEmpty()) {
            return Optional.of(ErrorCode.TENANT_NOT_READY);
        }
        return Optional.empty();
    }

    /**
     * Whether the token's issuer may speak for the tenant in this mode; fails closed. The shared issuer speaks for any
     * tenant, but never in realm mode. A tenant realm under the issuer base speaks only for the tenant whose
     * {@code identity.realm} it is, whatever the mode. Any other issuer (a service with no issuer base verifies one) may
     * carry realm mode only when the realm it names is the tenant's own; a tenant with no realm admits none.
     */
    private boolean issuerSpeaksFor(TenantRecord tenant, TenantMode mode, String issuer) {
        String ownRealm = tenant.identity().realm();
        if (issuer != null && issuer.equals(sharedIssuer)) {
            return mode != TenantMode.REALM;
        }
        Optional<String> baseRealm = TenantIssuers.realmUnder(issuerBase, issuer);
        if (baseRealm.isPresent()) {
            return baseRealm.get().equals(ownRealm);
        }
        return mode != TenantMode.REALM || realmOf(issuer).map(realm -> realm.equals(ownRealm)).orElse(false);
    }

    /** The realm an issuer URL names: the segment after {@code /realms/}; empty when it has none. */
    public static Optional<String> realmOf(String issuer) {
        if (issuer == null) {
            return Optional.empty();
        }
        int start = issuer.indexOf(REALMS);
        if (start < 0) {
            return Optional.empty();
        }
        String rest = issuer.substring(start + REALMS.length());
        int end = rest.indexOf('/');
        String realm = end < 0 ? rest : rest.substring(0, end);
        return realm.isEmpty() ? Optional.empty() : Optional.of(realm);
    }

    private static Optional<TenantMode> modeOf(String claim) {
        try {
            return Optional.of(TenantMode.of(claim));
        } catch (IllegalArgumentException notAMode) {
            return Optional.empty();
        }
    }
}

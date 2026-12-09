package {{root}}.core.tenancy;

import java.util.Optional;

import {{root}}.core.security.Caller;
import {{root}}.core.validation.ErrorCode;

/**
 * Whether a service serves a caller's tenant (P51, R3, R5): the decision of the tenant admission filter, free of any
 * request type, so every outcome is a plain unit test. It reads the caller, the token's {@code tenant_mode} claim and
 * issuer, and the {@link TenantDirectory}.
 */
public final class TenantAdmission {

    private static final String REALMS = "/realms/";

    private final TenantDirectory directory;
    private final TenancyProperties properties;

    public TenantAdmission(TenantDirectory directory, TenancyProperties properties) {
        this.directory = directory;
        this.properties = properties;
    }

    /**
     * The refusal for this caller, or empty when its tenant is admitted. The first of these that applies wins:
     * a service token (R5) or no tenant is {@code AUTH_REQUIRED}; a tenant the directory does not hold is
     * {@code TENANT_NOT_READY} (R3); {@code removed} is {@code AUTH_REQUIRED}; {@code suspended} and {@code offboarding}
     * are {@code TENANT_SUSPENDED}; {@code provisioning} is {@code TENANT_NOT_READY}; a mode the tenant does not use
     * (or a token that names none) is {@code TENANT_MODE_MISMATCH}; mode {@code realm} with an issuer that names no realm, or not
     * the tenant's own (a tenant with no realm has none), is {@code AUTH_REQUIRED}; a tenant with no placement for this service's context is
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
        // Fail closed: the issuer must name a realm, and it must be this tenant's own. A tenant with no realm admits none.
        if (mode.get() == TenantMode.REALM && !realmOf(issuer).map(realm -> realm.equals(tenant.identity().realm())).orElse(false)) {
            return Optional.of(ErrorCode.AUTH_REQUIRED);
        }
        if (properties.placesTenants() && tenant.placementFor(properties.context()).isEmpty()) {
            return Optional.of(ErrorCode.TENANT_NOT_READY);
        }
        return Optional.empty();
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

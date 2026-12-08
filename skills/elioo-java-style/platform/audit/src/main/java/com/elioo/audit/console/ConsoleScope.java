package com.elioo.audit.console;

import java.util.List;
import java.util.regex.Pattern;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;

/**
 * Whose rows a signed-in user may read (R8). In tenancy mode the console's tenant is the ID token's {@code tenant_id}
 * (a plain string claim): a tenant realm's auditor reads that tenant only. The {@code platform-auditor} of the platform
 * realm reads one tenant at a time, or {@value AuditSearch#NO_TENANT} for the rows with no tenant. An auditor with no
 * {@code tenant_id} reads the rows with no tenant only. With tenancy off, everything, as before.
 *
 * <p>The claim comes before the role: a user of a tenant realm is never platform-wide, whatever roles that realm
 * gave them. A page's {@code tenant} parameter is only a request; {@link #effectiveTenant} is what is read.
 *
 * @param tenantId the user's tenant: a slug, {@value AuditSearch#NO_TENANT} for none, or null for the platform
 * @param platform whether the user reads across tenants (they pick one), or, with tenancy off, everything; with
 *                 tenancy off {@code (null, true)} is also what everyone gets
 */
public record ConsoleScope(String tenantId, boolean platform) {

    static final String TENANT_CLAIM = "tenant_id";
    private static final Pattern SLUG = Pattern.compile("^[a-z][a-z0-9-]{1,30}$");

    /**
     * The scope of a signed-in user.
     *
     * @param tenancy whether {@code elioo.audit.tenancy.enabled}: off gives {@code (null, true)} to everyone
     */
    public static ConsoleScope of(OidcUser user, boolean tenancy) {
        if (!tenancy) {
            return new ConsoleScope(null, true);
        }
        if (user.getClaims().get(TENANT_CLAIM) instanceof String claim && !claim.isBlank()) {
            return new ConsoleScope(claim, false);
        }
        if (user.getAuthorities().stream().map(GrantedAuthority::getAuthority).anyMatch(ConsoleActors.PLATFORM_AUDITOR::equals)) {
            return new ConsoleScope(null, true);
        }
        return new ConsoleScope(AuditSearch.NO_TENANT, false);
    }

    /** As {@link #of(OidcUser, boolean)} for the signed-in {@code authentication}; anything but an OIDC user has no tenant. */
    public static ConsoleScope of(Authentication authentication, boolean tenancy) {
        if (authentication != null && authentication.getPrincipal() instanceof OidcUser user) {
            return of(user, tenancy);
        }
        return tenancy ? new ConsoleScope(AuditSearch.NO_TENANT, false) : new ConsoleScope(null, true);
    }

    /**
     * The tenant to read for a request that asked for {@code requested} (the {@code tenant} parameter; null when absent).
     *
     * @return a tenant's slug, or {@value AuditSearch#NO_TENANT}; only asked in tenancy mode: with it off the scope is
     *         {@code (null, true)}, the same as the platform-auditor's, and the console applies none
     * @throws AccessDeniedException  the user is not the platform's and asked for another tenant than their own
     * @throws InvalidSearchException the platform-auditor did not pick a tenant, or the one they gave is no slug
     */
    public String effectiveTenant(String requested) {
        if (!platform) {
            if (requested == null || requested.equals(tenantId)) {
                return tenantId;
            }
            throw new AccessDeniedException("another tenant's rows");
        }
        if (requested == null || !(AuditSearch.NO_TENANT.equals(requested) || SLUG.matcher(requested).matches())) {
            throw new InvalidSearchException(List.of("tenant"));
        }
        return requested;
    }

    /**
     * The tenant a console request reads: {@link #effectiveTenant} in tenancy mode; null with it off, which applies no
     * scope at all.
     */
    public static String tenantFor(Authentication authentication, boolean tenancy, String requested) {
        return tenancy ? of(authentication, true).effectiveTenant(requested) : null;
    }
}

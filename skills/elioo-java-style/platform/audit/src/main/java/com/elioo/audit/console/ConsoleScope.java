package com.elioo.audit.console;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;

import com.elioo.audit.store.KnownTenants;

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
     * The scope of a signed-in user. The tenant is the {@code tenant_id} claim of the ID token (the principal's); the
     * roles are the {@code authentication}'s own authorities, where {@link RealmRolesMapper} puts them: Spring Security's
     * OIDC login leaves the principal with its {@code OidcUserAuthority} and scopes only.
     *
     * @param tenancy whether {@code elioo.audit.tenancy.enabled}: off gives {@code (null, true)} to everyone
     * @throws AccessDeniedException the {@code tenant_id} claim is present but is not a tenant slug (a blank or a list,
     *                               {@value AuditSearch#NO_TENANT}): a claim that cannot be used is no tenant to fall
     *                               back from, and never reads as no claim
     */
    public static ConsoleScope of(Authentication authentication, boolean tenancy) {
        if (!tenancy) {
            return new ConsoleScope(null, true);
        }
        if (authentication == null || !(authentication.getPrincipal() instanceof OidcUser user)) {
            return new ConsoleScope(AuditSearch.NO_TENANT, false);
        }
        Map<String, Object> claims = user.getClaims();
        if (claims.containsKey(TENANT_CLAIM)) {
            if (claims.get(TENANT_CLAIM) instanceof String claim && SLUG.matcher(claim).matches()) {
                return new ConsoleScope(claim, false);
            }
            throw new OutOfScope("an unusable tenant claim");
        }
        if (authentication.getAuthorities().stream().map(GrantedAuthority::getAuthority)
                .anyMatch(ConsoleActors.PLATFORM_AUDITOR::equals)) {
            return new ConsoleScope(null, true);
        }
        return new ConsoleScope(AuditSearch.NO_TENANT, false);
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
            throw new OutOfScope("another tenant's rows");
        }
        if (requested == null || !(AuditSearch.NO_TENANT.equals(requested) || SLUG.matcher(requested).matches())) {
            throw new InvalidSearchException(List.of("tenant"));
        }
        return requested;
    }

    /**
     * The tenant a console request reads: {@link #effectiveTenant} in tenancy mode; null with it off, which applies no
     * scope at all. The platform-auditor's pick must also be a tenant the service has seen: a typed slug of none is
     * refused before anything is written, so it starts no {@code <slug>/console} stream. A tenant user's own tenant is
     * not asked: their realm signed them in.
     *
     * @throws InvalidSearchException as {@link #effectiveTenant}, or the platform-auditor's pick is no tenant in
     *                                {@code known}
     */
    public static String tenantFor(Authentication authentication, boolean tenancy, String requested,
            KnownTenants known) {
        if (!tenancy) {
            return null;
        }
        ConsoleScope scope = of(authentication, true);
        String tenant = scope.effectiveTenant(requested);
        if (scope.platform() && !AuditSearch.NO_TENANT.equals(tenant) && !known.contains(tenant)) {
            throw new InvalidSearchException(List.of("tenant"));
        }
        return tenant;
    }

    /**
     * The tenant whose console stream records a request that read {@code tenant} ({@link ConsoleAuditor}): the slug,
     * or null, the platform's {@code console}, for {@value AuditSearch#NO_TENANT} and for none (tenancy off).
     */
    public static String rowTenant(String tenant) {
        return tenant == null || AuditSearch.NO_TENANT.equals(tenant) ? null : tenant;
    }

    /**
     * The tenant whose console stream records what a signed-in user did when no tenant was read (a sign-in, a refusal):
     * in tenancy mode the {@code tenant_id} claim when it is a slug; else null, the platform's {@code console}. Never
     * refuses: an unusable claim is recorded in {@code console}, where its refusal is read.
     */
    public static String rowTenant(Authentication authentication, boolean tenancy) {
        if (tenancy && authentication != null && authentication.getPrincipal() instanceof OidcUser user
                && user.getClaims().get(TENANT_CLAIM) instanceof String claim && SLUG.matcher(claim).matches()) {
            return claim;
        }
        return null;
    }

    /**
     * The platform's own pages (digests, quarantine): with tenancy on, only the platform-auditor reads them, for they
     * hold every tenant's heads and records. With it off nothing is asked.
     *
     * @throws AccessDeniedException tenancy is on and the user is not platform-wide
     */
    public static void requirePlatform(Authentication authentication, boolean tenancy) {
        if (tenancy && !of(authentication, true).platform()) {
            throw new OutOfScope("a platform page");
        }
    }

    /**
     * A request outside the user's scope. {@link #reason()} is one of three fixed phrases, never a value from the
     * request, so the console's refusal row can name it.
     */
    public static final class OutOfScope extends AccessDeniedException {

        private final String reason;

        OutOfScope(String reason) {
            super(reason);
            this.reason = reason;
        }

        public String reason() {
            return reason;
        }
    }
}

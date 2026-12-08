package com.elioo.audit.console;

import java.util.List;
import java.util.Locale;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;

/**
 * Who an {@link Authentication} is, for the console's audit rows: the ID token's subject (an id, never a
 * name or an e-mail address) and the realm roles in their Keycloak spelling ({@code auditor}).
 */
public final class ConsoleActors {

    /** The role the console requires: of a tenant's realm, or the platform's. */
    public static final String AUDITOR = "ROLE_AUDITOR";
    /** The platform realm's auditor, who reads across tenants (R8). */
    public static final String PLATFORM_AUDITOR = "ROLE_PLATFORM-AUDITOR";

    private ConsoleActors() {
    }

    public static String actor(Authentication authentication) {
        if (authentication.getPrincipal() instanceof OidcUser user && user.getSubject() != null) {
            return user.getSubject();
        }
        return authentication.getName();
    }

    /** The roles as {@code auditor}, not {@code ROLE_AUDITOR}; other authorities (scopes, OIDC_USER) are left out. */
    public static List<String> roles(Authentication authentication) {
        return authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .filter(name -> name.startsWith(RealmRolesMapper.ROLE_PREFIX))
                .map(name -> name.substring(RealmRolesMapper.ROLE_PREFIX.length()).toLowerCase(Locale.ROOT))
                .toList();
    }

    /** Whether the user holds {@code ROLE_AUDITOR}: the console's one role with tenancy off. */
    public static boolean isAuditor(Authentication authentication) {
        return isAuditor(authentication, false);
    }

    /**
     * Whether the user may use the console: {@code ROLE_AUDITOR}, and with {@code tenancy} on also the platform realm's
     * {@code ROLE_PLATFORM-AUDITOR}. With tenancy off the platform-auditor role means nothing, as before tenancy.
     */
    public static boolean isAuditor(Authentication authentication, boolean tenancy) {
        return authentication.getAuthorities().stream().anyMatch(authority -> AUDITOR.equals(authority.getAuthority())
                || (tenancy && PLATFORM_AUDITOR.equals(authority.getAuthority())));
    }
}

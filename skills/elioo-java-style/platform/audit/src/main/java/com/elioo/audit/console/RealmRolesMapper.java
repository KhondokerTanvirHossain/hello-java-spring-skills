package com.elioo.audit.console;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.authority.mapping.GrantedAuthoritiesMapper;
import org.springframework.security.oauth2.core.oidc.user.OidcUserAuthority;

/**
 * Maps the realm roles of the ID token ({@code realm_access.roles}, Keycloak's claim) to
 * {@code ROLE_<UPPER>} authorities (GUIDE §6, §17): {@code auditor} becomes {@code ROLE_AUDITOR}. The roles
 * are read from the ID token the sign-in just verified, never from a token a browser could swap. Every
 * authority that comes in stays; a claim of any other shape adds no role.
 */
public class RealmRolesMapper implements GrantedAuthoritiesMapper {

    static final String REALM_ACCESS = "realm_access";
    static final String ROLES = "roles";
    static final String ROLE_PREFIX = "ROLE_";

    @Override
    public Collection<? extends GrantedAuthority> mapAuthorities(Collection<? extends GrantedAuthority> authorities) {
        Set<GrantedAuthority> mapped = new LinkedHashSet<>(authorities);
        for (GrantedAuthority authority : authorities) {
            if (authority instanceof OidcUserAuthority oidc) {
                realmRoles(oidc.getIdToken().getClaims()).forEach(role -> mapped.add(
                        new SimpleGrantedAuthority(ROLE_PREFIX + role.toUpperCase(Locale.ROOT))));
            }
        }
        return mapped;
    }

    /** The non-blank strings of {@code realm_access.roles}; nothing when the claim has another shape. */
    private static List<String> realmRoles(Map<String, Object> claims) {
        if (claims.get(REALM_ACCESS) instanceof Map<?, ?> realmAccess && realmAccess.get(ROLES) instanceof List<?> roles) {
            return roles.stream()
                    .filter(String.class::isInstance)
                    .map(String.class::cast)
                    .filter(role -> !role.isBlank())
                    .toList();
        }
        return List.of();
    }
}

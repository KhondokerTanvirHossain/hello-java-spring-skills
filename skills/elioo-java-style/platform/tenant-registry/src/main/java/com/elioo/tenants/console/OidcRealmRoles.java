package com.elioo.tenants.console;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.mapping.GrantedAuthoritiesMapper;
import org.springframework.security.oauth2.core.oidc.user.OidcUserAuthority;

/**
 * Maps the realm roles of the ID token ({@code realm_access.roles}, Keycloak's claim) to {@code ROLE_<UPPER>} authorities
 * (GUIDE §6, §17): {@code platform-admin} becomes {@code ROLE_PLATFORM-ADMIN}. The roles are read from the ID token the
 * sign-in just verified, never from a token a browser could swap, and by the same rule as the API's
 * {@link RealmRolesMapper}. Every authority that comes in stays.
 */
public class OidcRealmRoles implements GrantedAuthoritiesMapper {

    private final RealmRolesMapper roles = new RealmRolesMapper();

    @Override
    public Collection<? extends GrantedAuthority> mapAuthorities(Collection<? extends GrantedAuthority> authorities) {
        Set<GrantedAuthority> mapped = new LinkedHashSet<>(authorities);
        for (GrantedAuthority authority : authorities) {
            if (authority instanceof OidcUserAuthority oidc) {
                mapped.addAll(roles.fromClaims(oidc.getIdToken().getClaims()));
            }
        }
        return mapped;
    }
}

package com.elioo.tenants.console;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.springframework.core.convert.converter.Converter;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * Maps the realm roles of a token ({@code realm_access.roles}, Keycloak's claim) to {@code ROLE_<UPPER>} authorities
 * (GUIDE §6, §17): {@code platform-admin} becomes {@code ROLE_PLATFORM-ADMIN}. The audit service's mapper, for a
 * resource server's JWT. A claim of any other shape adds no role.
 */
public class RealmRolesMapper implements Converter<Jwt, Collection<GrantedAuthority>> {

    static final String REALM_ACCESS = "realm_access";
    static final String ROLES = "roles";
    static final String ROLE_PREFIX = "ROLE_";

    @Override
    public Collection<GrantedAuthority> convert(Jwt jwt) {
        return fromClaims(jwt.getClaims());
    }

    /** The authorities of the claims of a token, the ID token's too. */
    Collection<GrantedAuthority> fromClaims(Map<String, Object> claims) {
        Set<GrantedAuthority> mapped = new LinkedHashSet<>();
        realmRoles(claims).forEach(role -> mapped.add(new SimpleGrantedAuthority(ROLE_PREFIX + role.toUpperCase(Locale.ROOT))));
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

package com.elioo.appointment.core.security;

import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;

/**
 * What a verified token becomes (GUIDE §6): its roles, read from {@code elioo.security.roles-claim}, as
 * {@code ROLE_} authorities. A token that names no subject is refused: without a subject there is no userId to act as.
 * With tenancy on, a token that names a tenant also carries it ({@link TenantClaimsConverter}, P51); off, the claims are
 * ignored. {@code SecurityConfig} uses it for the single issuer, and the tenancy layer's issuer resolver for each
 * realm's, so every issuer's tokens become the same authentication.
 */
public final class KitJwtConverter implements Converter<Jwt, AbstractAuthenticationToken> {

    private final Converter<Jwt, ? extends AbstractAuthenticationToken> delegate;

    public KitJwtConverter(SecurityProperties properties, boolean tenancy) {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(jwt -> RolesClaim.read(jwt.getClaims(), properties.rolesClaim()).stream()
                .<GrantedAuthority>map(role -> new SimpleGrantedAuthority("ROLE_" + role))
                .toList());
        this.delegate = tenancy ? new TenantClaimsConverter(converter) : converter;
    }

    @Override
    public AbstractAuthenticationToken convert(Jwt token) {
        if (token.getSubject() == null || token.getSubject().isBlank()) {
            throw new InvalidBearerTokenException("The token names no subject");
        }
        return delegate.convert(token);
    }
}

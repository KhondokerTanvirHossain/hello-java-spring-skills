package com.elioo.appointment.core.security;

import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/**
 * Wraps the service's JWT converter so that a verified token that names a tenant becomes a
 * {@link TenantJwtAuthenticationToken}. Registered by {@code SecurityConfig} only when
 * {@code elioo.tenancy.enabled} is true: without it the claims are ignored and the authentication
 * is exactly what the delegate made.
 */
public final class TenantClaimsConverter implements Converter<Jwt, AbstractAuthenticationToken> {

    private final Converter<Jwt, ? extends AbstractAuthenticationToken> delegate;

    public TenantClaimsConverter(Converter<Jwt, ? extends AbstractAuthenticationToken> delegate) {
        this.delegate = delegate;
    }

    @Override
    public AbstractAuthenticationToken convert(Jwt jwt) {
        AbstractAuthenticationToken authentication = delegate.convert(jwt);
        return authentication instanceof JwtAuthenticationToken verified
                ? new TenantJwtAuthenticationToken(verified)
                : authentication;
    }
}

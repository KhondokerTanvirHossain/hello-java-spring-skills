package com.elioo.appointment.core.security;

import java.util.Arrays;
import java.util.List;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.web.authentication.AuthenticationConverter;
import org.springframework.security.web.authentication.preauth.PreAuthenticatedAuthenticationToken;

/** trust-gateway mode only: the identity header becomes the caller, the roles header their roles. */
public class TrustGatewayAuthenticationConverter implements AuthenticationConverter {

    private final String identityHeader;
    private final String rolesHeader;

    public TrustGatewayAuthenticationConverter(String identityHeader, String rolesHeader) {
        this.identityHeader = identityHeader;
        this.rolesHeader = rolesHeader;
    }

    /** The caller the headers name, or {@code null} (no identity header): the chain goes on unauthenticated. */
    @Override
    public Authentication convert(HttpServletRequest request) {
        String identity = request.getHeader(identityHeader);
        if (identity == null || identity.isBlank()) {
            return null;
        }
        String roles = request.getHeader(rolesHeader);
        List<GrantedAuthority> authorities = roles == null ? List.of() : Arrays.stream(roles.split(","))
                .map(RolesClaim::normalise)
                .filter(role -> !role.isEmpty())
                .<GrantedAuthority>map(role -> new SimpleGrantedAuthority("ROLE_" + role))
                .toList();
        return new PreAuthenticatedAuthenticationToken(identity, "n/a", authorities);
    }
}

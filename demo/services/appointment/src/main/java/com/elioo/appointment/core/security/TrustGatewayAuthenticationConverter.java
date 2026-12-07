package com.elioo.appointment.core.security;

import java.util.Arrays;
import java.util.List;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.web.authentication.preauth.PreAuthenticatedAuthenticationToken;
import org.springframework.security.web.server.authentication.ServerAuthenticationConverter;
import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Mono;

/** trust-gateway mode only: the identity header becomes the caller, the roles header their roles. */
public class TrustGatewayAuthenticationConverter implements ServerAuthenticationConverter {

    private final String identityHeader;
    private final String rolesHeader;

    public TrustGatewayAuthenticationConverter(String identityHeader, String rolesHeader) {
        this.identityHeader = identityHeader;
        this.rolesHeader = rolesHeader;
    }

    @Override
    public Mono<Authentication> convert(ServerWebExchange exchange) {
        String identity = exchange.getRequest().getHeaders().getFirst(identityHeader);
        if (identity == null || identity.isBlank()) {
            return Mono.empty();
        }
        String roles = exchange.getRequest().getHeaders().getFirst(rolesHeader);
        List<GrantedAuthority> authorities = roles == null ? List.of() : Arrays.stream(roles.split(","))
                .map(RolesClaim::normalise)
                .filter(role -> !role.isEmpty())
                .<GrantedAuthority>map(role -> new SimpleGrantedAuthority("ROLE_" + role))
                .toList();
        return Mono.just(new PreAuthenticatedAuthenticationToken(identity, "n/a", authorities));
    }
}

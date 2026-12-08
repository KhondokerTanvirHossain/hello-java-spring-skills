package com.elioo.tenants.console;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.MDC;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Puts the caller's name (a bearer token's, or a signed-in console user's) in the MDC as {@code consoleUser} for the rest of
 * the request, so every line after authentication names who acted. Not a bean: the security chains add it, once each (a bean
 * would run twice).
 */
public final class ConsoleUserFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        String actor = switch (authentication) {
            case JwtAuthenticationToken token -> Actors.of(token.getToken());
            case OAuth2AuthenticationToken token when token.getPrincipal() instanceof OidcUser user -> Actors.of(user);
            case null, default -> null;
        };
        if (actor == null) {
            chain.doFilter(request, response);
            return;
        }
        MDC.put(Actors.MDC_KEY, actor);
        try {
            chain.doFilter(request, response);
        } finally {
            MDC.remove(Actors.MDC_KEY);
        }
    }
}

package com.elioo.tenants.console;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.MDC;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Puts the caller's name in the MDC as {@code consoleUser} for the rest of the request, so every line after
 * authentication names who acted. Not a bean: the security chain adds it, once (a bean would run twice).
 */
public final class ConsoleUserFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (!(authentication instanceof JwtAuthenticationToken token)) {
            chain.doFilter(request, response);
            return;
        }
        MDC.put(Actors.MDC_KEY, Actors.of(token.getToken()));
        try {
            chain.doFilter(request, response);
        } finally {
            MDC.remove(Actors.MDC_KEY);
        }
    }
}

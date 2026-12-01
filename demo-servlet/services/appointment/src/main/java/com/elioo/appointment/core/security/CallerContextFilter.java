package com.elioo.appointment.core.security;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.MDC;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import com.elioo.appointment.core.filters.MDCKeys;

/**
 * Puts the authenticated caller's id in the MDC as {@code userId}, so every log line after
 * authentication carries it without anyone writing it (GUIDE §7, decided: D17), and removes it in
 * {@code finally}. Added to the security chain right after authentication; not a bean of its own,
 * or the servlet container would run it a second time outside the chain. The id is the token's
 * subject, logged as it is: the issuer must use an opaque id there. A subject that is an email, a
 * username or a phone number (or a trust-gateway header holding one) puts personal data on every
 * line; nothing here can tell the difference.
 */
public class CallerContextFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            chain.doFilter(request, response);
            return;
        }
        MDC.put(MDCKeys.USER_ID, authentication.getName());
        try {
            chain.doFilter(request, response);
        } finally {
            MDC.remove(MDCKeys.USER_ID);
        }
    }
}

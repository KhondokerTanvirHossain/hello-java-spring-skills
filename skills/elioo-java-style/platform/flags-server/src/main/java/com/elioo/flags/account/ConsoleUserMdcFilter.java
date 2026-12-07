package com.elioo.flags.account;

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

/**
 * Puts the signed-in console user's name in the MDC as {@value #CONSOLE_USER} for the rest of the
 * request, and removes it in {@code finally} (§5.8, GUIDE §7). {@code userId} stays unused here: it
 * is reserved for the opaque token subjects of the business services, and a console username is not
 * one. Added to chain 3 right after authentication; not a bean, or the servlet container would run it
 * a second time, outside the chain.
 */
public final class ConsoleUserMdcFilter extends OncePerRequestFilter {

    /** The MDC key; logback-spring.xml writes it to the JSON lines. */
    public static final String CONSOLE_USER = "consoleUser";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            chain.doFilter(request, response);
            return;
        }
        MDC.put(CONSOLE_USER, authentication.getName());
        try {
            chain.doFilter(request, response);
        } finally {
            MDC.remove(CONSOLE_USER);
        }
    }
}

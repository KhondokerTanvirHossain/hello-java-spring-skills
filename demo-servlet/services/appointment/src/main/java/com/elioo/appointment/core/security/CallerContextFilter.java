package com.elioo.appointment.core.security;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import com.elioo.appointment.core.filters.HeaderNames;
import com.elioo.appointment.core.filters.MDCKeys;
import com.elioo.appointment.core.filters.UserIdBaggage;

import io.micrometer.tracing.BaggageInScope;
import io.micrometer.tracing.Tracer;
import lombok.extern.slf4j.Slf4j;

/**
 * Puts the authenticated caller's id in the MDC as {@code userId}, so every log line after
 * authentication carries it without anyone writing it (GUIDE §7, decided: D17), and removes it in
 * {@code finally}. Added to the security chain right after authentication; not a bean of its own,
 * or the servlet container would run it a second time outside the chain. The id is the token's
 * subject, logged as it is: the issuer must use an opaque id there. A subject that is an email, a
 * username or a phone number (or a trust-gateway header holding one) puts personal data on every
 * line; nothing here can tell the difference.
 *
 * <p>The subject is also the request's {@code userId} W3C baggage while the chain runs (accepted:
 * P42), so every outbound call carries {@code baggage: userId=<subject>}. Baggage is logging only:
 * the token wins over a caller's baggage, and a caller's {@code userId} that differs is one WARN
 * ({@link UserIdBaggage#WARNING}) that logs neither value. Baggage never authenticates; this filter
 * reads it only after a token has, and the caller's entry never enters the trace context
 * ({@code core/config/BaggageConfig}). With no {@link Tracer} (a slice test) there is no baggage,
 * only the MDC.
 */
@Slf4j
public class CallerContextFilter extends OncePerRequestFilter {

    private final ObjectProvider<Tracer> tracer;

    public CallerContextFilter(ObjectProvider<Tracer> tracer) {
        this.tracer = tracer;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            chain.doFilter(request, response);
            return;
        }
        String subject = authentication.getName();
        MDC.put(MDCKeys.USER_ID, subject);
        try {
            UserIdBaggage.fromHeader(request.getHeader(HeaderNames.BAGGAGE))
                .filter(claimed -> !claimed.equals(subject))
                .ifPresent(claimed -> log.warn(UserIdBaggage.WARNING));
            Tracer current = tracer.getIfAvailable();
            if (current == null) {
                chain.doFilter(request, response);
                return;
            }
            try (BaggageInScope baggage = current.createBaggageInScope(MDCKeys.USER_ID, subject)) {
                chain.doFilter(request, response);
            }
        } finally {
            MDC.remove(MDCKeys.USER_ID);
        }
    }
}

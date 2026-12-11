package com.elioo.appointment.core.security;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.filter.OncePerRequestFilter;

import com.elioo.appointment.core.filters.MDCKeys;

import io.micrometer.tracing.BaggageInScope;
import io.micrometer.tracing.Tracer;

/**
 * Makes the authenticated caller's id the request's {@code userId} W3C baggage for the rest of the
 * request (GUIDE §7, accepted: P42), so it reaches the MDC (a correlation field) and every outbound
 * call carries {@code baggage: userId=<subject>} (a remote field), with {@code tenantId=<slug>} beside
 * it when the token names a tenant (P51; a remote field only where the tenancy layer lists it). The subject is the one
 * {@link CallerContextFilter} logs ({@link CallerContextFilter#userIdOf}: a trusted service token
 * keeps the {@code userId} it was sent); it is read from the security context, so a request the chain
 * refused never gets here, and an anonymous caller puts no baggage. With no {@link Tracer} (a slice
 * test) there is no baggage.
 *
 * <p>A servlet filter right after Spring Security's chain ({@code SecurityConfig}), not inside it.
 * Spring Security observes its chain with a span whose scope opens before the chain's first filter
 * and closes when the request leaves the chain; a baggage scope opened inside the chain would close
 * after it, out of order, and the thread's tracing context would go back to the one the baggage
 * scope opened in: the chain's ended span, and the caller's {@code userId}, left on a pooled thread
 * for its next request. Here the scope opens and closes between the chain's spans.
 */
public class CallerBaggageFilter extends OncePerRequestFilter {

    private final ObjectProvider<Tracer> tracer;
    private final String serviceAuthority;

    public CallerBaggageFilter(ObjectProvider<Tracer> tracer, SecurityProperties properties) {
        this.tracer = tracer;
        this.serviceAuthority = properties.serviceAuthority();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String userId = CallerContextFilter.userIdOf(request, serviceAuthority);
        Tracer current = userId == null ? null : tracer.getIfAvailable();
        if (current == null) {
            chain.doFilter(request, response);
            return;
        }
        String tenantId = CallerContextFilter.tenantIdOf(serviceAuthority);
        try (BaggageInScope baggage = current.createBaggageInScope(MDCKeys.USER_ID, userId);
             BaggageInScope tenant = tenantId == null ? null : current.createBaggageInScope(MDCKeys.TENANT_ID, tenantId)) {
            chain.doFilter(request, response);
        }
    }
}

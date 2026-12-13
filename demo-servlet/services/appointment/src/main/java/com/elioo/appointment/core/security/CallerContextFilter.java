package com.elioo.appointment.core.security;

import java.io.IOException;
import java.util.Collections;
import java.util.List;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.MDC;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.filter.ServerHttpObservationFilter;

import com.elioo.appointment.core.filters.HeaderNames;
import com.elioo.appointment.core.filters.MDCKeys;
import com.elioo.appointment.core.filters.UserIdBaggage;
import com.elioo.appointment.core.validation.ErrorCode;

import io.micrometer.common.KeyValue;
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
 * <p>The subject is also the request's {@code userId} W3C baggage (accepted: P42), opened by
 * {@link CallerBaggageFilter} once the request has left the chain: a tracing scope opened here would
 * close out of order with Spring Security's own and leave its span on the thread. Baggage is logging
 * only: the token wins over a caller's baggage, and a caller's {@code userId} that differs is one
 * WARN ({@link UserIdBaggage#WARNING}) that logs neither value. The one exception is a trusted
 * internal service's own token (a JWT holding {@code elioo.security.service-role}): it acts for a
 * user, so the {@code userId} it was sent is kept, with no WARN ({@link #userIdOf}); a service token
 * sent none logs its own subject. Baggage never authenticates; this filter reads it only after a
 * token has, and the caller's entry never enters the trace context ({@code core/config/BaggageConfig}),
 * so a request with no token never carries one.
 *
 * <p>The filter builds the request's {@link Caller} once and stores it in the request attribute
 * {@link #CALLER_ATTRIBUTE}, which {@link CallerArgumentResolver} reads first. That is where
 * {@code X-Subject-Ref} applies (P51, R16), only with tenancy on: an {@code api-client} token's valid
 * header makes {@code userId} {@code ref:<value>} (roles and tenant stay the token's), its malformed
 * one is 400 {@code FIELD_INVALID}, and any other token's header is ignored with one WARN
 * ({@link SubjectRef#WARNING}). A valid value is logged as the {@code userId}, like any subject (P30); a
 * malformed or ignored one is never logged.
 *
 * <p>A token that names a tenant (P51) puts {@code tenantId} in the MDC, the baggage and the span attribute
 * {@code tenant.id}, except a service token's: it carries no tenant (R5), so whatever its claims name is
 * dropped from the {@link Caller}, the logs, the baggage and the span.
 *
 * <p>One order, as on the reactive stack (GUIDE §6): the token's own {@code userId} and {@code tenantId} go
 * into the MDC first, so every line after authentication carries them, a refusal's included; then strict
 * mode's {@link TokenRevocationCheck} (a revoked token is 401 {@code AUTH_REQUIRED} whatever its other
 * headers, the check failing is 503); then {@code X-Subject-Ref}; then the chain, with the {@code userId}
 * the recorded {@link Caller} names.
 */
@Slf4j
public class CallerContextFilter extends OncePerRequestFilter {

    /** The span attribute holding the caller's tenant (P51). */
    static final String SPAN_TENANT_ID = "tenant.id";

    /** Request attribute holding the request's {@link Caller}; absent for an anonymous request. */
    public static final String CALLER_ATTRIBUTE = Caller.class.getName();

    private final String serviceAuthority;
    private final SecurityErrorWriter errorWriter;
    private final TokenRevocationCheck revocationCheck;

    /** Without a revocation check: modes standard and trust-gateway. */
    public CallerContextFilter(SecurityProperties properties, SecurityErrorWriter errorWriter) {
        this(properties, errorWriter, null);
    }

    /** {@code revocationCheck} is strict mode's, or null for none. */
    public CallerContextFilter(SecurityProperties properties, SecurityErrorWriter errorWriter,
                               TokenRevocationCheck revocationCheck) {
        this.serviceAuthority = properties.serviceAuthority();
        this.errorWriter = errorWriter;
        this.revocationCheck = revocationCheck;
    }

    /** The authenticated caller's id (the token's subject), or null for none or an anonymous caller. */
    static String authenticatedSubject() {
        Authentication authentication = SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return null;
        }
        return authentication.getName();
    }

    /**
     * The tenant the verified token names, or null: none, an anonymous caller, a service token (R5: it
     * carries no tenant, so it never logs one) or tenancy off (the converter that reads the claims is
     * only registered with tenancy on). Never read from a header or from baggage.
     */
    static String tenantIdOf(String serviceAuthority) {
        Authentication authentication = SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication();
        return authentication instanceof TenantJwtAuthenticationToken tenant && authentication.isAuthenticated()
                && !isServiceToken(authentication, serviceAuthority)
                ? tenant.tenantId()
                : null;
    }

    /** True for a JWT-authenticated caller whose token holds the service role (read from the verified token only). */
    private static boolean isServiceToken(Authentication authentication, String serviceAuthority) {
        return authentication instanceof JwtAuthenticationToken
                && authentication.getAuthorities().stream().anyMatch(role -> serviceAuthority.equals(role.getAuthority()));
    }

    /**
     * The {@code userId} the request logs and sends on, or null for an anonymous request: the
     * token's subject, except that a service token keeps the {@code userId} its baggage names.
     */
    static String userIdOf(HttpServletRequest request, String serviceAuthority) {
        String subject = authenticatedSubject();
        if (subject == null) {
            return null;
        }
        if (request.getAttribute(CALLER_ATTRIBUTE) instanceof Caller caller && !subject.equals(caller.userId())) {
            return caller.userId();
        }
        Authentication authentication = SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication();
        return isServiceToken(authentication, serviceAuthority)
                ? UserIdBaggage.fromHeader(request.getHeader(HeaderNames.BAGGAGE)).orElse(subject)
                : subject;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String subject = authenticatedSubject();
        if (subject == null) {
            chain.doFilter(request, response);
            return;
        }
        Authentication authentication = SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication();
        // The token's own identity first: every line from here on carries it, a refusal's included.
        MDC.put(MDCKeys.USER_ID, userIdOf(request, serviceAuthority));
        String tenantId = tenantIdOf(serviceAuthority);
        if (tenantId != null) {
            MDC.put(MDCKeys.TENANT_ID, tenantId);
            // The server span carries the tenant (P51); a high-cardinality key never becomes a metric tag.
            ServerHttpObservationFilter.findObservationContext(request)
                .ifPresent(context -> context.addHighCardinalityKeyValue(KeyValue.of(SPAN_TENANT_ID, tenantId)));
        }
        try {
            // Strict mode: a revoked token is refused before any header of the request is read.
            if (refusedByRevocation(request, response, authentication)) {
                return;
            }
            if (!subject.isBlank()) {
                Caller caller = CallerArgumentResolver.toCaller(authentication);
                if (caller.hasTenant() && isServiceToken(authentication, serviceAuthority)) {
                    // A service token carries no tenant (R5): whatever it names is neither admitted nor logged.
                    caller = new Caller(caller.userId(), caller.roles(), null);
                }
                List<String> subjectRefs = Collections.list(request.getHeaders(HeaderNames.SUBJECT_REF));
                if (!subjectRefs.isEmpty() && authentication instanceof TenantJwtAuthenticationToken tenant) {
                    if (TenantJwtAuthenticationToken.API_CLIENT.equals(tenant.tenantMode())) {
                        String ref = subjectRefs.size() == 1 ? SubjectRef.userIdOf(subjectRefs.getFirst()).orElse(null) : null;
                        if (ref == null) {
                            errorWriter.write(request, response, ErrorCode.FIELD_INVALID, SubjectRef.INVALID);
                            return;
                        }
                        caller = new Caller(ref, caller.roles(), caller.tenantId());
                    } else {
                        log.warn(SubjectRef.WARNING);
                    }
                }
                request.setAttribute(CALLER_ATTRIBUTE, caller);
            }
            // The recorded caller's: ref:<value> when X-Subject-Ref applied, else the token's own.
            String userId = userIdOf(request, serviceAuthority);
            MDC.put(MDCKeys.USER_ID, userId);
            if (!isServiceToken(authentication, serviceAuthority)) {
                UserIdBaggage.fromHeader(request.getHeader(HeaderNames.BAGGAGE))
                    .filter(claimed -> !claimed.equals(userId))
                    .ifPresent(claimed -> log.warn(UserIdBaggage.WARNING));
            }
            chain.doFilter(request, response);
        } finally {
            MDC.remove(MDCKeys.USER_ID);
            MDC.remove(MDCKeys.TENANT_ID);
        }
    }

    /**
     * Strict mode's check, when this filter has one: true when the request was answered here. A revoked
     * token is 401 {@code AUTH_REQUIRED}; the check itself failing (its store down) is 503, decided here
     * and logged once with its stack trace, so the error never leaves the chain for the last-resort 500.
     */
    private boolean refusedByRevocation(HttpServletRequest request, HttpServletResponse response,
                                        Authentication authentication) throws IOException {
        if (revocationCheck == null || !(authentication instanceof JwtAuthenticationToken token)) {
            return false;
        }
        boolean revoked;
        try {
            revoked = revocationCheck.isRevoked(token.getToken());
        } catch (RuntimeException e) {
            log.error("Token revocation check failed at {}: {}", request.getRequestURI(), e.getClass().getSimpleName(), e);
            errorWriter.write(request, response, ErrorCode.DOWNSTREAM_UNAVAILABLE);
            return true;
        }
        if (revoked) {
            errorWriter.write(request, response, ErrorCode.AUTH_REQUIRED);
            return true;
        }
        return false;
    }
}

package {{root}}.core.security;

import java.io.IOException;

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

import {{root}}.core.filters.HeaderNames;
import {{root}}.core.filters.MDCKeys;
import {{root}}.core.filters.UserIdBaggage;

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
 */
@Slf4j
public class CallerContextFilter extends OncePerRequestFilter {

    /** The span attribute holding the caller's tenant (P51). */
    static final String SPAN_TENANT_ID = "tenant.id";

    private final String serviceAuthority;

    public CallerContextFilter(SecurityProperties properties) {
        this.serviceAuthority = properties.serviceAuthority();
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
     * The tenant the verified token names, or null: none, an anonymous caller, or tenancy off (the
     * converter that reads the claims is only registered with tenancy on). Never read from a header
     * or from baggage.
     */
    static String tenantIdOf() {
        Authentication authentication = SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication();
        return authentication instanceof TenantJwtAuthenticationToken tenant && authentication.isAuthenticated()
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
        MDC.put(MDCKeys.USER_ID, userIdOf(request, serviceAuthority));
        String tenantId = tenantIdOf();
        if (tenantId != null) {
            MDC.put(MDCKeys.TENANT_ID, tenantId);
            // The server span carries the tenant (P51); a high-cardinality key never becomes a metric tag.
            ServerHttpObservationFilter.findObservationContext(request)
                .ifPresent(context -> context.addHighCardinalityKeyValue(KeyValue.of(SPAN_TENANT_ID, tenantId)));
        }
        try {
            Authentication authentication = SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication();
            if (!isServiceToken(authentication, serviceAuthority)) {
                UserIdBaggage.fromHeader(request.getHeader(HeaderNames.BAGGAGE))
                    .filter(claimed -> !claimed.equals(subject))
                    .ifPresent(claimed -> log.warn(UserIdBaggage.WARNING));
            }
            chain.doFilter(request, response);
        } finally {
            MDC.remove(MDCKeys.USER_ID);
            MDC.remove(MDCKeys.TENANT_ID);
        }
    }
}

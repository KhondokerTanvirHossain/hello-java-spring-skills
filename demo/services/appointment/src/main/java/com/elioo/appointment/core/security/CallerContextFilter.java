package com.elioo.appointment.core.security;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.http.server.reactive.observation.ServerRequestObservationContext;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.elioo.appointment.core.filters.HeaderNames;
import com.elioo.appointment.core.filters.MDCKeys;
import com.elioo.appointment.core.filters.UserIdBaggage;
import com.elioo.appointment.core.validation.ErrorCode;

import io.micrometer.common.KeyValue;
import io.micrometer.tracing.contextpropagation.reactor.ReactorBaggage;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;

/**
 * Puts the authenticated caller's id into the Reactor context as {@code userId}, so every log
 * line after authentication carries it without anyone writing it (GUIDE §7, decided: D17), and the
 * {@link Caller} into the exchange attribute {@link #CALLER_ATTRIBUTE}, for kit code that must
 * decide without subscribing, such as the route gate's mapping condition. Runs in the security
 * chain, right after authentication. The id is the token's subject, logged as it
 * is: the issuer must use an opaque id there. A subject that is an email, a username or a phone
 * number (or a trust-gateway header holding one) puts personal data on every line; nothing here
 * can tell the difference.
 *
 * <p>The subject is also the request's {@code userId} W3C baggage (accepted: P42), written into the
 * Reactor context with {@link ReactorBaggage}, so every outbound call carries
 * {@code baggage: userId=<subject>}. Baggage is logging only: the token wins over a caller's
 * baggage, and a caller's {@code userId} that differs is one WARN ({@link UserIdBaggage#WARNING})
 * that logs neither value. The one exception is a trusted internal service's own token (a JWT
 * holding {@code elioo.security.service-role}): it acts for a user, so the {@code userId} it was
 * sent is kept, with no WARN; a service token sent none logs its own subject. Baggage never
 * authenticates; this filter reads it only after a token has, and the caller's entry never enters
 * the trace context ({@code core/config/BaggageConfig}), so a request with no token never carries one.
 * Two writers put {@code userId} in the MDC, the kit's context accessor and Boot's baggage
 * correlation, always with the same value, so neither can contradict the other.
 *
 * <p>A token that names a tenant (P51) adds {@code tenantId} the same two ways (the MDC key and the
 * baggage) and the span attribute {@code tenant.id}; tenancy off never produces a tenant. A service
 * token (it holds {@code elioo.security.service-role}) carries no tenant (R5): whatever its claims name is
 * dropped from the {@link Caller}, the logs, the baggage and the span. This filter only logs the tenant:
 * the tenant admission binds {@code TenantContext}.
 *
 * <p>The recorded {@link Caller} is the one {@link CallerArgumentResolver} hands out, with
 * {@code X-Subject-Ref} applied (P51, R16), only with tenancy on: an {@code api-client} token's valid
 * header makes {@code userId} {@code ref:<value>} (roles and tenant stay the token's), its malformed
 * one is 400 {@code FIELD_INVALID}, and any other token's header is ignored with one WARN
 * ({@link SubjectRef#WARNING}). A valid value is logged as the {@code userId}, like any subject (P30); a
 * malformed or ignored one is never logged.
 *
 * <p>One order, as on the servlet stack (GUIDE §6): the token's own {@code userId} and {@code tenantId} go
 * into the Reactor context first, so every line after authentication carries them, a refusal's included;
 * then strict mode's {@link TokenRevocationCheck} (a revoked token is 401 {@code AUTH_REQUIRED} whatever
 * its other headers, the check failing is 503); then {@code X-Subject-Ref}; then the chain, with the
 * {@code userId} the recorded {@link Caller} names. The revocation check's own outbound call carries no
 * {@code userId} baggage: the baggage is opened for the chain only.
 *
 * <p>Why {@link ReactorBaggage} and not a baggage scope around {@code chain.filter}: a scope is a
 * thread-local, opened on the thread that subscribes and closed on the one that completes. When
 * they differ (the issuer's keys fetched on a client thread), the close is ignored and the first
 * thread keeps the request's baggage and span for whatever runs on it next. {@link ReactorBaggage}
 * needs Micrometer's baggage accessor to reach the outbound call, registered by
 * {@code core/logging/BaggagePropagationConfig}; with it, the baggage is opened and closed around
 * every signal on the same thread.
 */
@Slf4j
public class CallerContextFilter implements WebFilter {

    /**
     * Exchange attribute holding the request's {@link Caller}; absent for an anonymous request. Also the
     * Reactor context key under which the same {@link Caller} travels, for code that cannot see the
     * exchange, such as the audit outbox's actor.
     */
    public static final String CALLER_ATTRIBUTE = Caller.class.getName();

    /** The span attribute holding the caller's tenant (P51). */
    static final String SPAN_TENANT_ID = "tenant.id";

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

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        return ReactiveSecurityContextHolder.getContext()
            .map(SecurityContext::getAuthentication)
            .filter(authentication -> authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken))
            .flatMap(authentication -> authenticated(exchange, chain, authentication).thenReturn(true))
            .switchIfEmpty(Mono.defer(() -> chain.filter(exchange).thenReturn(false)))
            .then();
    }

    /**
     * An authenticated request, in one order (GUIDE §6), as on the servlet stack: the token's own
     * {@code userId} and {@code tenantId} go into the Reactor context first, so every line after
     * authentication carries them, a refusal's included; then strict mode's revocation check (a revoked
     * token is 401 whatever its other headers); then {@code X-Subject-Ref}; then the chain, as the
     * recorded caller.
     */
    private Mono<Void> authenticated(ServerWebExchange exchange, WebFilterChain chain, Authentication authentication) {
        Caller token = CallerArgumentResolver.toCaller(authentication);
        boolean service = isServiceToken(authentication);
        if (service && token.hasTenant()) {
            // A service token carries no tenant (R5): whatever it names is neither admitted nor logged.
            token = new Caller(token.userId(), token.roles(), null);
        }
        Caller tokenCaller = token;
        Optional<String> claimed = UserIdBaggage.fromHeader(exchange.getRequest().getHeaders().getFirst(HeaderNames.BAGGAGE));
        return revocation(exchange, authentication)
            .flatMap(revocation -> switch (revocation) {
                case REVOKED -> errorWriter.write(exchange, ErrorCode.AUTH_REQUIRED);
                case UNKNOWN -> errorWriter.write(exchange, ErrorCode.DOWNSTREAM_UNAVAILABLE);
                case LIVE -> asRecordedCaller(exchange, chain, authentication, tokenCaller, service, claimed);
            })
            .contextWrite(logContext(service ? claimed.orElse(tokenCaller.userId()) : tokenCaller.userId(),
                tokenCaller.tenantId()));
    }

    /**
     * Strict mode's check, when this filter has one. A revoked token is 401; the check itself failing
     * (its store down) is 503, decided here and logged once with its stack trace, so the error never
     * leaves the filter for Boot's default handling.
     */
    private Mono<Revocation> revocation(ServerWebExchange exchange, Authentication authentication) {
        if (revocationCheck == null || !(authentication instanceof JwtAuthenticationToken token)) {
            return Mono.just(Revocation.LIVE);
        }
        return Mono.defer(() -> revocationCheck.isRevoked(token.getToken()))
            .map(revoked -> revoked ? Revocation.REVOKED : Revocation.LIVE)
            .defaultIfEmpty(Revocation.LIVE)
            .onErrorResume(e -> {
                log.error("Token revocation check failed at {}: {}", exchange.getRequest().getPath().value(),
                    e.getClass().getSimpleName(), e);
                return Mono.just(Revocation.UNKNOWN);
            });
    }

    private enum Revocation { LIVE, REVOKED, UNKNOWN }

    /**
     * {@code X-Subject-Ref} applied (only with tenancy on): an {@code api-client} token's malformed header is
     * 400, logged with the client's own {@code userId}; then the chain runs as the recorded caller.
     */
    private Mono<Void> asRecordedCaller(ServerWebExchange exchange, WebFilterChain chain, Authentication authentication,
                                        Caller token, boolean service, Optional<String> claimed) {
        Caller caller = token;
        // getOrEmpty keeps each header value raw: getValuesAsList splits on commas and drops empty tokens,
        // so an empty or comma-only header would read as absent and let a malformed one through (R16)
        List<String> subjectRefs = exchange.getRequest().getHeaders().getOrEmpty(HeaderNames.SUBJECT_REF);
        boolean ignoredRef = false;
        if (!subjectRefs.isEmpty() && authentication instanceof TenantJwtAuthenticationToken tenant) {
            if (TenantJwtAuthenticationToken.API_CLIENT.equals(tenant.tenantMode())) {
                String ref = subjectRefs.size() == 1 ? SubjectRef.userIdOf(subjectRefs.getFirst()).orElse(null) : null;
                if (ref == null) {
                    return errorWriter.write(exchange, ErrorCode.FIELD_INVALID, SubjectRef.INVALID);
                }
                caller = new Caller(ref, caller.roles(), caller.tenantId());
            } else {
                ignoredRef = true;
            }
        }
        Caller effective = caller;
        exchange.getAttributes().put(CALLER_ATTRIBUTE, effective);
        String subject = caller.userId();
        String userId = service ? claimed.orElse(subject) : subject;
        String tenantId = caller.tenantId();
        Map<String, String> baggage = tenantId == null
            ? Map.of(MDCKeys.USER_ID, userId)
            : Map.of(MDCKeys.USER_ID, userId, MDCKeys.TENANT_ID, tenantId);
        tagServerSpan(exchange, tenantId);
        return warnIfSubjectRefIgnored(ignoredRef)
            .then(warnIfBaggageDiffers(claimed, subject, service))
            .then(Mono.defer(() -> chain.filter(exchange)))
            .contextWrite(logContext(userId, tenantId))
            .contextWrite(Context.of(CALLER_ATTRIBUTE, effective))
            .contextWrite(ReactorBaggage.append(baggage));
    }

    /** The MDC keys this filter writes into the Reactor context: {@code userId}, and {@code tenantId} when there is one. */
    private static Context logContext(String userId, String tenantId) {
        return tenantId == null ? Context.of(MDCKeys.USER_ID, userId)
            : Context.of(MDCKeys.USER_ID, userId, MDCKeys.TENANT_ID, tenantId);
    }

    /**
     * The server span carries the tenant (P51). A high-cardinality key becomes a span attribute and
     * never a metric tag. Without the server observation (a slice test) there is no span to tag.
     */
    private static void tagServerSpan(ServerWebExchange exchange, String tenantId) {
        if (tenantId == null) {
            return;
        }
        ServerRequestObservationContext.findCurrent(exchange.getAttributes())
            .ifPresent(context -> context.addHighCardinalityKeyValue(KeyValue.of(SPAN_TENANT_ID, tenantId)));
    }

    /** True for a JWT-authenticated caller whose token holds the service role (read from the verified token only). */
    private boolean isServiceToken(Authentication authentication) {
        return authentication instanceof JwtAuthenticationToken
            && authentication.getAuthorities().stream().anyMatch(role -> serviceAuthority.equals(role.getAuthority()));
    }

    /** One WARN, inside the request's context, when a token that is no api-client's sent {@code X-Subject-Ref}; never its value. */
    private static Mono<Void> warnIfSubjectRefIgnored(boolean ignored) {
        return ignored ? Mono.fromRunnable(() -> log.warn(SubjectRef.WARNING)) : Mono.empty();
    }

    /** One WARN, inside the request's context (so the line carries the subject as userId), when a user token's caller's baggage names another. */
    private static Mono<Void> warnIfBaggageDiffers(Optional<String> claimed, String subject, boolean service) {
        boolean differs = !service && claimed.filter(userId -> !userId.equals(subject)).isPresent();
        return differs ? Mono.fromRunnable(() -> log.warn(UserIdBaggage.WARNING)) : Mono.empty();
    }

    /** The request's caller, as this filter recorded it; {@code null} for an anonymous request. */
    public static Caller callerOf(ServerWebExchange exchange) {
        return exchange.getAttribute(CALLER_ATTRIBUTE);
    }
}

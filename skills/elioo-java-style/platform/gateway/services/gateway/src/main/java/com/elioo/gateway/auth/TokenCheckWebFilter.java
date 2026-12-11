package com.elioo.gateway.auth;

import java.time.Duration;
import java.util.Optional;

import org.springframework.http.HttpHeaders;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.elioo.gateway.core.filters.MDCKeys;
import com.elioo.gateway.core.validation.ErrorCode;
import com.elioo.gateway.edge.GatewayAttributes;
import com.elioo.gateway.error.Refusals;
import com.elioo.gateway.route.RouteTarget;
import com.elioo.gateway.tenant.TenantDecision;
import com.elioo.gateway.tenant.TenantGate;
import com.elioo.gateway.tenant.TenantHeaders;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;

/**
 * The gate of every chain that serves the app host (P49): a request on a route that needs a token goes
 * on only after an active verdict, with that same token as its bearer and the subject as its caller.
 * <ul>
 *   <li>A public route, or a request no route owns (it ends as 404, not 401): the client's
 *       {@code Authorization} is removed and the request goes on unchecked.</li>
 *   <li>No token from the source: 401 {@code AUTH_REQUIRED}, without a check. The source failing (a
 *       session that cannot be read, a refresh that cannot reach the auth server): 503
 *       {@code DOWNSTREAM_UNAVAILABLE}, as for an unavailable verdict.</li>
 *   <li>{@code Active(sub)}: the tenant gate judges the request. Admitted: {@link GatewayAttributes#USER_ID}
 *       is the subject ({@code ref:<value>} for a subject reference; baggage, the access line),
 *       {@code Authorization} becomes {@code Bearer <token>}, and the subject (and the tenant, when
 *       there is one) is in the MDC. Refused by the gate: its code, and the session goes on (R24).</li>
 *   <li>{@code Inactive}: 401 {@code AUTH_REQUIRED}, after the source is told (a session ends).</li>
 *   <li>{@code Unavailable}: 503 {@code DOWNSTREAM_UNAVAILABLE} with {@code Retry-After: 10}, never 401.</li>
 * </ul>
 * Not a bean: each chain adds its own, so it never runs outside Spring Security's chains.
 */
@Slf4j
public final class TokenCheckWebFilter implements WebFilter {

    private static final Duration RETRY_AFTER = Duration.ofSeconds(10);

    private final TokenCheck tokenCheck;
    private final Refusals refusals;
    private final TokenSource source;
    private final TenantGate gate;

    /** Tenancy off: every active token is admitted with no tenant. */
    public TokenCheckWebFilter(TokenCheck tokenCheck, Refusals refusals, TokenSource source) {
        this(tokenCheck, refusals, source, TenantGate.OFF);
    }

    public TokenCheckWebFilter(TokenCheck tokenCheck, Refusals refusals, TokenSource source, TenantGate gate) {
        this.tokenCheck = tokenCheck;
        this.refusals = refusals;
        this.source = source;
        this.gate = gate;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        RouteTarget target = exchange.getAttribute(GatewayAttributes.ROUTE_TARGET);
        if (target == null || target.publicRoute()) {
            return chain.filter(exchange.mutate()
                    .request(request -> request.headers(headers -> headers.remove(HttpHeaders.AUTHORIZATION)))
                    .build());
        }
        return source.token(exchange)
                .defaultIfEmpty(Optional.empty())
                .map(token -> token.filter(value -> !value.isBlank())
                        .map(value -> check(exchange, chain, value))
                        .orElseGet(() -> refusals.refuse(exchange, ErrorCode.AUTH_REQUIRED)))
                // Only the source's own failure: the check and the rest of the chain run after this.
                .onErrorResume(error -> {
                    log.error("The request's token could not be read: {}", error.toString());
                    return Mono.just(unavailable(exchange));
                })
                .flatMap(answer -> answer);
    }

    private Mono<Void> check(ServerWebExchange exchange, WebFilterChain chain, String token) {
        return tokenCheck.check(token)
                .onErrorResume(error -> Mono.just(new TokenVerdict.Unavailable("error")))
                .defaultIfEmpty(new TokenVerdict.Unavailable("empty"))
                .flatMap(verdict -> switch (verdict) {
                    case TokenVerdict.Active active when active.sub() != null && !active.sub().isBlank() ->
                            admit(exchange, chain, token, active);
                    case TokenVerdict.Active _, TokenVerdict.Inactive _ -> rejected(exchange);
                    case TokenVerdict.Unavailable _ -> unavailable(exchange);
                });
    }

    /** 401 in any case: a session that cannot be ended now is checked, and refused, again next time. */
    private Mono<Void> rejected(ServerWebExchange exchange) {
        return source.rejected(exchange)
                .onErrorResume(error -> {
                    log.warn("The rejected token's holder could not be ended: {}", error.toString());
                    return Mono.empty();
                })
                .then(Mono.defer(() -> refusals.refuse(exchange, ErrorCode.AUTH_REQUIRED)));
    }

    private Mono<Void> unavailable(ServerWebExchange exchange) {
        return refusals.refuse(exchange, ErrorCode.DOWNSTREAM_UNAVAILABLE, RETRY_AFTER);
    }

    /**
     * The token is live; the tenant gate judges the request. A refusal of the gate is the tenant's, never the
     * token's (Ruling R24): the source is not told, so a session goes on. A gate that fails is the gateway's own
     * trouble: 503, as for an unavailable verdict.
     */
    private Mono<Void> admit(ServerWebExchange exchange, WebFilterChain chain, String token,
            TokenVerdict.Active active) {
        return gate.decide(exchange, active)
                .onErrorResume(error -> {
                    log.error("The tenant gate failed: {}", error.toString());
                    return Mono.empty();
                })
                .map(answer -> switch (answer) {
                    case TenantGate.Admit admit -> relay(exchange, chain, token, active.sub(), admit);
                    case TenantDecision.Refuse refuse -> refuse.retryAfter() == null
                            ? refusals.refuse(exchange, refuse.code())
                            : refusals.refuse(exchange, refuse.code(), refuse.retryAfter());
                })
                .switchIfEmpty(Mono.defer(() -> Mono.just(unavailable(exchange))))
                .flatMap(done -> done);
    }

    private static Mono<Void> relay(ServerWebExchange exchange, WebFilterChain chain, String token, String sub,
            TenantGate.Admit admit) {
        String userId = admit.subjectRef().map(ref -> "ref:" + ref).orElse(sub);
        exchange.getAttributes().put(GatewayAttributes.USER_ID, userId);
        if (admit.tenant() != null) {
            exchange.getAttributes().put(GatewayAttributes.TENANT, admit.tenant());
        }
        ServerWebExchange relayed = exchange.mutate()
                .request(request -> request.headers(headers -> {
                    headers.set(HttpHeaders.AUTHORIZATION, "Bearer " + token);
                    admit.subjectRef().ifPresent(ref -> headers.set(TenantHeaders.SUBJECT_REF, ref));
                }))
                .build();
        Context context = Context.of(MDCKeys.USER_ID, userId);
        if (admit.tenant() != null) {
            context = context.put(MDCKeys.TENANT_ID, admit.tenant().id());
        }
        return chain.filter(relayed).contextWrite(context);
    }
}

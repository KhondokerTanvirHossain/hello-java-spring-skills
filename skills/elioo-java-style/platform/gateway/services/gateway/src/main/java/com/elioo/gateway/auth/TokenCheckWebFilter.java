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
 *   <li>{@code Active(sub)}: {@link GatewayAttributes#USER_ID} is the subject (baggage, the access
 *       line), {@code Authorization} becomes {@code Bearer <token>}, and the subject is in the MDC.</li>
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

    public TokenCheckWebFilter(TokenCheck tokenCheck, Refusals refusals, TokenSource source) {
        this.tokenCheck = tokenCheck;
        this.refusals = refusals;
        this.source = source;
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
                            relay(exchange, chain, token, active.sub());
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

    private static Mono<Void> relay(ServerWebExchange exchange, WebFilterChain chain, String token, String sub) {
        exchange.getAttributes().put(GatewayAttributes.USER_ID, sub);
        ServerWebExchange relayed = exchange.mutate()
                .request(request -> request.headers(headers -> headers.set(HttpHeaders.AUTHORIZATION, "Bearer " + token)))
                .build();
        return chain.filter(relayed).contextWrite(Context.of(MDCKeys.USER_ID, sub));
    }
}

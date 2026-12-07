package com.elioo.gateway.limit;

import java.util.Optional;

import org.springframework.core.Ordered;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.elioo.gateway.auth.keycloak.KeycloakEndpoints;
import com.elioo.gateway.core.validation.ErrorCode;
import com.elioo.gateway.edge.GatewayAttributes;
import com.elioo.gateway.error.Refusals;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

/**
 * Layers 1 and 2, before any token check: every request counts against its client's IP (layer 1), and
 * credential submissions on the auth host ({@code POST /realms/<realm>/login-actions/**}) against a second,
 * tighter bucket (layer 2). Assets, {@code token} and {@code certs} get layer 1 only. A refusal is 429
 * {@code RATE_LIMITED} with {@code Retry-After}.
 */
@Component
@RequiredArgsConstructor
public class IpRateLimitFilter implements WebFilter, Ordered {

    private final RateLayers layers;
    private final Refusals refusals;
    private final Optional<KeycloakEndpoints> keycloak;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String ip = ClientKeys.canonical(exchange.getAttribute(GatewayAttributes.CLIENT_IP));
        return layers.ip().check("ip:" + ip)
                .flatMap(decision -> {
                    if (!decision.allowed()) {
                        return refusals.refuse(exchange, ErrorCode.RATE_LIMITED, decision.retryAfter());
                    }
                    if (!isCredentialSubmission(exchange)) {
                        return chain.filter(exchange);
                    }
                    return layers.signIn().check("signin:" + ip)
                            .flatMap(signIn -> signIn.allowed() ? chain.filter(exchange)
                                    : refusals.refuse(exchange, ErrorCode.RATE_LIMITED, signIn.retryAfter()));
                });
    }

    /** Judged only on a path the allowlist has already accepted (a target exists), so no path trick reaches it. */
    private boolean isCredentialSubmission(ServerWebExchange exchange) {
        if (!Boolean.TRUE.equals(exchange.getAttribute(GatewayAttributes.AUTH_HOST))
                || exchange.getAttribute(GatewayAttributes.ROUTE_TARGET) == null
                || !HttpMethod.POST.equals(exchange.getRequest().getMethod())) {
            return false;
        }
        return keycloak.map(k -> exchange.getRequest().getURI().getRawPath()
                .startsWith("/realms/" + k.realm() + "/login-actions/")).orElse(false);
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 30;
    }
}

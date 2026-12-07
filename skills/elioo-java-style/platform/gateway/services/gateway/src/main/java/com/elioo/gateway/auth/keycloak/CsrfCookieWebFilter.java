package com.elioo.gateway.auth.keycloak;

import org.springframework.security.web.server.csrf.CsrfToken;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import reactor.core.publisher.Mono;

/**
 * Writes the {@code XSRF-TOKEN} cookie. Spring Security's CSRF token is deferred: the cookie is set only
 * once something subscribes to it, and the gateway renders no page that would; the web app needs the
 * cookie to echo it in {@code X-XSRF-TOKEN}. Not a bean: the session chain adds it after its CSRF filter.
 */
public final class CsrfCookieWebFilter implements WebFilter {

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        Mono<CsrfToken> token = exchange.getAttribute(CsrfToken.class.getName());
        if (token == null) {
            return chain.filter(exchange);
        }
        return token.then(Mono.defer(() -> chain.filter(exchange)));
    }
}

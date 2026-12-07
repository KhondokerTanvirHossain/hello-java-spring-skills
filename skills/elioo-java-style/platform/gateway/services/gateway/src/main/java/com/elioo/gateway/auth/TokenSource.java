package com.elioo.gateway.auth;

import java.util.Optional;

import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Mono;

/** Where a chain finds the token to check: the request's bearer, or the session's access token. */
@FunctionalInterface
public interface TokenSource {

    /** The token, or empty when the request has none; never a blank one. An error is answered 503. */
    Mono<Optional<String>> token(ServerWebExchange exchange);

    /**
     * The auth server called the token inactive, and the request is about to be answered 401. A bearer
     * belongs to the client, so nothing is kept; a session forgets it by ending.
     */
    default Mono<Void> rejected(ServerWebExchange exchange) {
        return Mono.empty();
    }
}

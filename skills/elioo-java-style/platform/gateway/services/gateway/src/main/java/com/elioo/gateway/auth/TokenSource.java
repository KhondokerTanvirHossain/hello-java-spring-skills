package com.elioo.gateway.auth;

import java.util.Optional;

import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Mono;

/** Where a chain finds the token to check: the request's bearer, or the session's access token. */
@FunctionalInterface
public interface TokenSource {

    /** The token, or empty when the request has none; never a blank one. */
    Mono<Optional<String>> token(ServerWebExchange exchange);
}

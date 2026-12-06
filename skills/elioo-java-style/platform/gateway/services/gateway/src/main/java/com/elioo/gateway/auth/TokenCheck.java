package com.elioo.gateway.auth;

import reactor.core.publisher.Mono;

/** Asks the auth server whether a token is live. Never cached, never fails: trouble is {@link TokenVerdict.Unavailable}. */
public interface TokenCheck {

    Mono<TokenVerdict> check(String token);
}

package com.elioo.gateway.auth.keycloak;

import java.text.ParseException;
import java.util.Optional;

import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtValidationException;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import com.elioo.gateway.auth.TokenVerdict;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * A local look at a bearer token before the auth server is asked: signature (against Keycloak's key set)
 * and expiry only. It spares the auth server the garbage, forged and expired tokens; it never says a
 * token is active, because revocation lives only at the auth server.
 */
@Slf4j
public final class LocalJwtPreCheck {

    private final ReactiveJwtDecoder decoder;

    public LocalJwtPreCheck(ReactiveJwtDecoder decoder) {
        this.decoder = decoder;
    }

    /**
     * Empty: locally fine, ask the auth server. Otherwise {@code Inactive("malformed" | "signature" | "expired")},
     * {@code Unavailable("keys")} when the key set cannot be fetched, or {@code Unavailable("refused")} when the
     * auth server answers the key set with a 4xx (the realm is missing): up, so the breaker does not count it.
     */
    public Mono<Optional<TokenVerdict>> check(String token) {
        return Mono.defer(() -> decoder.decode(token))
                .map(jwt -> Optional.<TokenVerdict>empty())
                .onErrorResume(e -> Mono.just(Optional.of(verdictFor(e))));
    }

    private static TokenVerdict verdictFor(Throwable e) {
        if (e instanceof JwtValidationException) {
            return new TokenVerdict.Inactive("expired");
        }
        if (e instanceof BadJwtException) {
            // Not a JWT at all (it does not parse), or a JWT the key set does not vouch for.
            return e.getCause() instanceof ParseException
                    ? new TokenVerdict.Inactive("malformed") : new TokenVerdict.Inactive("signature");
        }
        if (refusedByTheAuthServer(e)) {
            log.error("Token pre-check unavailable: the auth server refused the key set (4xx)");
            return new TokenVerdict.Unavailable(TokenVerdict.Unavailable.REFUSED);
        }
        log.error("Token pre-check unavailable: the key set could not be read ({})", e.getClass().getSimpleName());
        return new TokenVerdict.Unavailable("keys");
    }

    /** The key set's fetch got a 4xx, which Spring Security wraps (in an {@code IllegalStateException} or a {@code JwtException}). */
    private static boolean refusedByTheAuthServer(Throwable e) {
        Throwable c = e;
        for (int depth = 0; c != null && depth < 16; depth++) {
            if (c instanceof WebClientResponseException response && response.getStatusCode().is4xxClientError()) {
                return true;
            }
            c = c.getCause() == c ? null : c.getCause();
        }
        return false;
    }
}

package com.elioo.gateway.auth;

/** What the auth server (or the local pre-check) said about a token. Reasons are fixed words, never token content. */
public sealed interface TokenVerdict {

    /** The token is live and names a subject; the claims are the tenant's, read from the introspection answer. */
    record Active(String sub, TokenClaims claims) implements TokenVerdict {

        public Active(String sub) {
            this(sub, TokenClaims.NONE);
        }
    }

    /** The token is not live (malformed, wrongly signed, expired, revoked): 401 AUTH_REQUIRED. */
    record Inactive(String reason) implements TokenVerdict {}

    /** No usable answer: 503 DOWNSTREAM_UNAVAILABLE, never 401. */
    record Unavailable(String reason) implements TokenVerdict {}
}

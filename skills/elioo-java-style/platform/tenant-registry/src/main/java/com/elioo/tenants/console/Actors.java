package com.elioo.tenants.console;

import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.jwt.Jwt;

/** Who a request is made by, as the registry's history and logs name them. */
public final class Actors {

    /** The log key of the caller's name (beside {@code userId}). */
    public static final String MDC_KEY = "consoleUser";
    private static final int MAX_LENGTH = 200;

    private Actors() {
    }

    /** The token's {@code preferred_username}, or else its subject, at most 200 characters (the history's limit). */
    public static String of(Jwt token) {
        return of(token.getClaimAsString("preferred_username"), token.getSubject());
    }

    /** The signed-in user's {@code preferred_username}, or else the subject, of the ID token the sign-in verified. */
    public static String of(OidcUser user) {
        return of(user.getPreferredUsername(), user.getSubject());
    }

    private static String of(String name, String subject) {
        String actor = name != null && !name.isBlank() ? name : subject;
        if (actor == null || actor.isBlank()) {
            throw new IllegalArgumentException("a token names its caller by username or subject");
        }
        return actor.length() > MAX_LENGTH ? actor.substring(0, MAX_LENGTH) : actor;
    }
}

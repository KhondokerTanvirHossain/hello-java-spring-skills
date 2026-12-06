package com.elioo.gateway.auth;

import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpRequest;

/**
 * A request's bearer token (RFC 6750): exactly one {@code Authorization} value, {@code Bearer <token>},
 * the scheme in any case, the token in the b64token alphabet. Anything else, a blank token included,
 * is no token, so it never reaches the token check.
 */
public final class BearerTokens {

    private static final String SCHEME = "Bearer";
    private static final Pattern BEARER = Pattern.compile("^Bearer ([A-Za-z0-9._~+/-]+=*)$", Pattern.CASE_INSENSITIVE);

    private BearerTokens() {
    }

    /** The token of the request's one {@code Bearer} value; empty for none, two values, or a malformed one. */
    public static Optional<String> from(ServerHttpRequest request) {
        List<String> values = request.getHeaders().getOrEmpty(HttpHeaders.AUTHORIZATION);
        if (values.size() != 1) {
            return Optional.empty();
        }
        Matcher matcher = BEARER.matcher(values.get(0));
        return matcher.matches() ? Optional.of(matcher.group(1)) : Optional.empty();
    }

    /** True when any {@code Authorization} value names the Bearer scheme, well formed or not. */
    public static boolean claimed(ServerHttpRequest request) {
        return request.getHeaders().getOrEmpty(HttpHeaders.AUTHORIZATION).stream()
                .map(String::trim)
                .anyMatch(value -> value.regionMatches(true, 0, SCHEME, 0, SCHEME.length())
                        && (value.length() == SCHEME.length() || Character.isWhitespace(value.charAt(SCHEME.length()))));
    }
}

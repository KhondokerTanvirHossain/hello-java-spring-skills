package com.elioo.gateway.route;

import java.util.List;

import org.springframework.http.HttpMethod;
import org.springframework.http.server.PathContainer;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/** A configured route key, {@code "<METHOD> <pattern>"}, such as {@code GET /api/v2/appointment/admin/reports/**}. */
public record RouteKey(HttpMethod method, PathPattern pattern, String text) {

    private static final List<String> METHODS = List.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS");

    /** Throws {@link IllegalArgumentException} for anything else: a bad key stops the gateway at startup. */
    public static RouteKey parse(String text) {
        if (text == null) {
            throw new IllegalArgumentException("A route key is '<METHOD> <pattern>', not null");
        }
        int space = text.indexOf(' ');
        if (space <= 0 || !METHODS.contains(text.substring(0, space))) {
            throw new IllegalArgumentException("A route key is '<METHOD> <pattern>' with a standard method: " + text);
        }
        String pattern = text.substring(space + 1).trim();
        if (!pattern.startsWith("/")) {
            throw new IllegalArgumentException("A route key's pattern starts with '/': " + text);
        }
        try {
            return new RouteKey(HttpMethod.valueOf(text.substring(0, space)),
                    PathPatternParser.defaultInstance.parse(pattern), text);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("A route key's pattern does not parse: " + text, e);
        }
    }

    public boolean matches(HttpMethod requestMethod, String path) {
        return method.equals(requestMethod) && pattern.matches(PathContainer.parsePath(path));
    }
}

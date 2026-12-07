package com.elioo.gateway.route;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * An app-host path, {@code /api/v<n>/<service>/<role>/<rest>}, read from the raw (undecoded) path.
 * A path with a dot segment, an empty segment, a matrix parameter, a backslash or an encoded slash,
 * dot or backslash is not an API path at all: what the gateway matches is what the service gets.
 */
public record ApiPath(int version, String service, String role, String rest) {

    private static final Pattern SHAPE = Pattern
            .compile("^/api/v([1-9][0-9]{0,2})/([a-z][a-z0-9-]{0,62})/([a-z][a-z0-9-]{0,62})/(.+)$");
    private static final List<String> FORBIDDEN = List.of("..", "//", ";", "\\", "%2f", "%2e", "%5c");

    public static Optional<ApiPath> parse(String rawPath) {
        if (rawPath == null || containsForbidden(rawPath)) {
            return Optional.empty();
        }
        Matcher m = SHAPE.matcher(rawPath);
        if (!m.matches()) {
            return Optional.empty();
        }
        return Optional.of(new ApiPath(Integer.parseInt(m.group(1)), m.group(2), m.group(3), m.group(4)));
    }

    static boolean containsForbidden(String rawPath) {
        String lower = rawPath.toLowerCase(Locale.ROOT);
        return FORBIDDEN.stream().anyMatch(lower::contains);
    }

    public boolean isPublic() {
        return "public".equals(role);
    }
}

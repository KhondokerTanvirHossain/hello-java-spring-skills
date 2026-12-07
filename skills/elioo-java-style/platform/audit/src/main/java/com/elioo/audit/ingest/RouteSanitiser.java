package com.elioo.audit.ingest;

import java.util.regex.Pattern;

/**
 * Masks a route again before it is stored (GUIDE §17): the gateway sends it masked, but an older or
 * buggy emitter may not, and a raw id or a query string is personal data in a table kept 180 days.
 * Drops everything from the first {@code ?} or {@code #}; a segment that is a UUID or only digits becomes
 * {@code {id}}.
 */
public final class RouteSanitiser {

    private static final Pattern UUID_SEGMENT = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final Pattern NUMBER_SEGMENT = Pattern.compile("[0-9]+");
    private static final String MASK = "{id}";

    private RouteSanitiser() {
    }

    /**
     * @param route    the route to store
     * @param changed  whether it differs from what was sent
     */
    public record Result(String route, boolean changed) {
    }

    public static Result sanitise(String route) {
        int cut = cutAt(route);
        String path = cut < 0 ? route : route.substring(0, cut);
        // limit -1 keeps a trailing empty segment, so "/x/12/" stays "/x/{id}/".
        String[] segments = path.split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            if (UUID_SEGMENT.matcher(segments[i]).matches() || NUMBER_SEGMENT.matcher(segments[i]).matches()) {
                segments[i] = MASK;
            }
        }
        String sanitised = String.join("/", segments);
        return new Result(sanitised, !sanitised.equals(route));
    }

    private static int cutAt(String route) {
        int query = route.indexOf('?');
        int fragment = route.indexOf('#');
        if (query < 0) {
            return fragment;
        }
        return fragment < 0 ? query : Math.min(query, fragment);
    }
}

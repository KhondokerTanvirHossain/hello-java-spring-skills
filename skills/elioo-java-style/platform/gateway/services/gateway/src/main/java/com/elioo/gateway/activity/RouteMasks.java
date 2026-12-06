package com.elioo.gateway.activity;

import java.util.regex.Pattern;

/**
 * The path as it is logged and recorded (A§5.6): every segment that is a UUID or all digits becomes
 * {@code {id}}, and the whole is capped at 512 characters. Never a query: the caller passes the path only.
 */
public final class RouteMasks {

    static final int MAX_LENGTH = 512;
    private static final Pattern ID_SEGMENT = Pattern.compile(
            "[0-9]+|[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private RouteMasks() {
    }

    public static String mask(String path) {
        if (path == null) {
            return "";
        }
        String[] segments = path.split("/", -1);
        StringBuilder masked = new StringBuilder(path.length());
        for (int i = 0; i < segments.length; i++) {
            if (i > 0) {
                masked.append('/');
            }
            masked.append(ID_SEGMENT.matcher(segments[i]).matches() ? "{id}" : segments[i]);
        }
        return masked.length() > MAX_LENGTH ? masked.substring(0, MAX_LENGTH) : masked.toString();
    }
}

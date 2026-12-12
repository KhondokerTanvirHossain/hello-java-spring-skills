package com.elioo.tenants.tenant;

import java.util.Locale;
import java.util.regex.Pattern;

/** Host names as the registry keeps them: lower case, no trailing dot, so one host is one key whatever way it was written. */
public final class Hosts {

    /** RFC 1123 labels of 1 to 63 characters joined by dots. */
    private static final Pattern NAME = Pattern.compile("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*$");
    public static final int MAX_LENGTH = 253;

    private Hosts() {
    }

    /** Lower case, and one trailing dot removed. Null stays null. */
    public static String normalize(String host) {
        if (host == null) {
            return null;
        }
        String lower = host.toLowerCase(Locale.ROOT);
        return lower.endsWith(".") ? lower.substring(0, lower.length() - 1) : lower;
    }

    /** True when the (normalized) host is a name of at most 253 characters. */
    public static boolean valid(String host) {
        return host != null && host.length() <= MAX_LENGTH && NAME.matcher(host).matches();
    }
}

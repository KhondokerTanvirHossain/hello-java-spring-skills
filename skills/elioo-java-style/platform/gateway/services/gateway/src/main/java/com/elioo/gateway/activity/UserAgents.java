package com.elioo.gateway.activity;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** What the gateway reads from a {@code User-Agent}: the app's own build and the platform, never the raw string. */
public final class UserAgents {

    private static final int MAX = 64;
    private static final int MAX_INPUT = 512;
    private static final ClientAgent NONE = new ClientAgent(null, null);
    private static final Pattern APP = Pattern.compile(
            "^([A-Za-z][A-Za-z0-9-]{0,31})/(\\d+(?:\\.\\d+){0,3}) \\((Android|iOS|iPadOS) (\\d+(?:\\.\\d+)*)");
    private static final Pattern EDGE = Pattern.compile("Edg/(\\d{1,4})");
    private static final Pattern CHROME = Pattern.compile("Chrome/(\\d{1,4})");
    private static final Pattern FIREFOX = Pattern.compile("Firefox/(\\d{1,4})");
    private static final Pattern SAFARI = Pattern.compile("Version/(\\d{1,4})[.\\d]* (?:Mobile/\\S+ )?Safari/");

    private UserAgents() {
    }

    /**
     * The app form {@code Name/1.2.3 (Android 14; ...)} gives {@code ("Name/1.2.3", "Android 14")}; a browser
     * gives {@code (null, "Chrome 120")}; anything else, empty or too long gives {@code (null, null)}.
     */
    public static ClientAgent parse(String userAgent) {
        if (userAgent == null || userAgent.isEmpty() || userAgent.length() > MAX_INPUT) {
            return NONE;
        }
        Matcher app = APP.matcher(userAgent);
        if (app.find()) {
            return new ClientAgent(cap(app.group(1) + "/" + app.group(2)), cap(app.group(3) + " " + app.group(4)));
        }
        // Edge and Opera carry "Chrome/" and "Safari/" too: the more specific name is tried first.
        String family = browser(EDGE, "Edge", userAgent);
        if (family == null) {
            family = browser(CHROME, "Chrome", userAgent);
        }
        if (family == null) {
            family = browser(FIREFOX, "Firefox", userAgent);
        }
        if (family == null) {
            family = browser(SAFARI, "Safari", userAgent);
        }
        return family == null ? NONE : new ClientAgent(null, cap(family));
    }

    private static String browser(Pattern pattern, String name, String userAgent) {
        Matcher matcher = pattern.matcher(userAgent);
        return matcher.find() ? name + " " + matcher.group(1) : null;
    }

    private static String cap(String value) {
        return value.length() > MAX ? value.substring(0, MAX) : value;
    }
}

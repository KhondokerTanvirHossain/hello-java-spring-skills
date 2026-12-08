package com.elioo.tenants.lifecycle;

import java.util.regex.Pattern;

/** Turns a step's exception into the text kept in the step's row: short, and with no credential in it. */
public final class StepErrors {

    private static final int MAX = 500;
    private static final Pattern USERINFO = Pattern.compile("(?i)([a-z][a-z0-9+.-]*://)[^/\\s@]*@");
    /** From the key to the end: a value may hold anything, so nothing after the key is kept. */
    private static final Pattern SECRET = Pattern.compile("(?is)(password|secret|token)=.*");

    private StepErrors() {
    }

    /**
     * The exception's class simple name and message, at most 500 characters. Userinfo of a URL becomes {@code ***},
     * and everything after {@code password=}, {@code secret=} or {@code token=} is replaced by {@code ***}.
     */
    public static String describe(Throwable e) {
        String text = e.getClass().getSimpleName();
        if (e.getMessage() != null && !e.getMessage().isBlank()) {
            text += ": " + e.getMessage();
        }
        text = USERINFO.matcher(text).replaceAll("$1***@");
        text = SECRET.matcher(text).replaceFirst("$1=***");
        return text.length() <= MAX ? text : text.substring(0, MAX);
    }
}

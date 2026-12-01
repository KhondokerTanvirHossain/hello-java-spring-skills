package com.elioo.appointment.core.filters;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The request's trace id as the logs and the response carry it (GUIDE §7, decided: D18). A
 * client's value is kept only if it is letters, digits and dashes, 64 at most: anything else
 * (a newline that forges a log line, a payload) is replaced by a new id.
 */
public final class TraceIds {

    private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9-]{1,64}");

    private TraceIds() {
    }

    public static String acceptOrNew(String candidate) {
        if (candidate != null && SAFE.matcher(candidate).matches()) {
            return candidate;
        }
        return UUID.randomUUID().toString().replace("-", "");
    }
}

package com.elioo.appointment.core.util.exception;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a pass-through log line may say about a failure (GUIDE §7): the ErrorCode name for an
 * AppException, the exception's class name otherwise. Never the message: a message can carry
 * personal data (P2).
 */
public final class ErrorCodes {

    private static final Pattern CONSTRAINT = Pattern.compile("constraint \"([A-Za-z0-9_]+)\"");

    private ErrorCodes() {
    }

    public static String of(Throwable e) {
        if (e instanceof AppException appException) {
            return appException.getErrorCode().name();
        }
        return e == null ? "null" : e.getClass().getSimpleName();
    }

    /**
     * The name of the constraint a database error reports, or {@code "unknown"} (accepted: P17).
     * Only the name is read from the driver's message; the message itself, which carries the
     * row's values ({@code Key (mobile)=(...)}), is never logged or returned.
     */
    public static String constraintName(Throwable e) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable t = e; t != null && seen.add(t); t = t.getCause()) {
            String text = t.getMessage();
            if (text != null) {
                Matcher matcher = CONSTRAINT.matcher(text);
                if (matcher.find()) {
                    return matcher.group(1);
                }
            }
        }
        return "unknown";
    }
}

package com.elioo.appointment.core.util;

/**
 * The one place a personal value is masked for a log line (GUIDE §7, decided: D17). Prefer logging
 * an id: a database key tells support everything and the reader nothing.
 *
 * <p>Masks fully by default. {@code elioo.logging.pii.visible-chars} shows that many characters at
 * each end, for a project whose applicable law and agreements allow it; a value no longer than
 * twice that stays fully masked. Not for API responses: a response that shows part of a number is
 * a wire contract, kept in its own method.
 */
public final class PiiMasker {

    private static final String MASK = "****";

    private final int visibleChars;

    public PiiMasker(int visibleChars) {
        this.visibleChars = Math.max(visibleChars, 0);
    }

    public String mask(String value) {
        if (value == null || visibleChars == 0 || value.length() <= 2 * visibleChars) {
            return MASK;
        }
        return value.substring(0, visibleChars) + MASK + value.substring(value.length() - visibleChars);
    }
}

package com.elioo.appointment.core.validation;

import java.math.BigInteger;

import com.elioo.appointment.core.util.exception.AppException;

/**
 * The page-size cap (GUIDE §6, accepted: P39): one request's rows, memory and database time stay
 * bounded. A {@code size} above the cap is refused, never clamped in silence.
 */
public final class PageSizeRule {

    public static final int MAX_PAGE_SIZE = 100;
    public static final String SIZE_PARAMETER = "size";

    private static final BigInteger CAP = BigInteger.valueOf(MAX_PAGE_SIZE);

    private PageSizeRule() {
    }

    /**
     * Null, blank, or not all digits: no-op (Spring's resolver applies its default). All digits and
     * above 100, at any length: {@code AppException(FIELD_INVALID, "Invalid fields: size")}. The
     * value is compared as a number of any size, so no input reaches an {@code int} parse.
     */
    public static void check(String rawSize) {
        if (rawSize == null || rawSize.isEmpty() || !allAsciiDigits(rawSize)) {
            return;
        }
        if (new BigInteger(rawSize).compareTo(CAP) > 0) {
            throw new AppException(ErrorCode.FIELD_INVALID, "Invalid fields: " + SIZE_PARAMETER);
        }
    }

    private static boolean allAsciiDigits(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }
}

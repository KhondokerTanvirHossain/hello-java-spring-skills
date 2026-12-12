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
     * Null, empty, or not a number Spring's resolver could read: no-op (it applies its default). A
     * number above 100, at any length: {@code AppException(FIELD_INVALID, "Invalid fields: size")}.
     * "A number" is what the resolver's {@code Integer.parseInt} reads: an optional {@code +} or
     * {@code -}, then decimal digits of any script ({@link Character#digit}), so {@code +500}, or 500 in
     * fullwidth digits, is refused too, never clamped to 100 in silence. {@link BigInteger}
     * reads the same syntax at any length, so no input reaches an {@code int} parse here.
     */
    public static void check(String rawSize) {
        if (rawSize == null || rawSize.isEmpty()) {
            return;
        }
        BigInteger size;
        try {
            size = new BigInteger(rawSize);
        } catch (NumberFormatException notANumber) {
            return;
        }
        if (size.compareTo(CAP) > 0) {
            throw new AppException(ErrorCode.FIELD_INVALID, "Invalid fields: " + SIZE_PARAMETER);
        }
    }
}

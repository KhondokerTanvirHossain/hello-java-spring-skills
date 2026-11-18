package {{root}}.core.util;

/**
 * The single place personal data is masked for logging (GUIDE §7).
 *
 * <p>These produce values safe to log. They are not for API responses: a response that
 * deliberately shows part of a number is a wire contract, kept in its own method.
 * Prefer logging an id over masking a value.
 */
public final class PiiMasker {

    private static final String FULLY_MASKED = "****";

    private PiiMasker() {
    }

    /** Mobile number as {@code ****} + last 4 digits. */
    public static String mobile(String value) {
        if (value == null || value.length() < 4) {
            return FULLY_MASKED;
        }
        return FULLY_MASKED + value.substring(value.length() - 4);
    }

    /** Username as first 3 characters + {@code ****} + last 3. */
    public static String username(String value) {
        if (value == null || value.length() < 6) {
            return FULLY_MASKED;
        }
        return value.substring(0, 3) + FULLY_MASKED + value.substring(value.length() - 3);
    }

    /** Email as first character + {@code ****} + the domain. */
    public static String email(String value) {
        if (value == null || value.isBlank()) {
            return FULLY_MASKED;
        }
        int at = value.indexOf('@');
        if (at <= 0) {
            return FULLY_MASKED;
        }
        return value.charAt(0) + FULLY_MASKED + value.substring(at);
    }

    /** A personal name, reduced to its initial. */
    public static String name(String value) {
        if (value == null || value.isBlank()) {
            return FULLY_MASKED;
        }
        return value.charAt(0) + FULLY_MASKED;
    }
}

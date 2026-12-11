package com.elioo.tenants.tenant;

import java.time.LocalDate;
import java.time.Period;
import java.util.regex.Pattern;

/**
 * What happens to a tenant's audit streams when it is removed (R6): {@code with-data} (they go with the tenant's
 * data) or an ISO-8601 period such as {@code P2Y}, counted from the removal, of at most 100 years. A null period is
 * {@code with-data}.
 */
public record AuditRetention(Period period) {

    /** The longest period: the removal's date plus it must stay computable, and nothing is kept longer than a century. */
    public static final int MAX_YEARS = 100;
    /** The text of a period over {@value #MAX_YEARS} years. */
    public static final String TOO_LONG = "audit retention is at most " + MAX_YEARS + " years";

    private static final String WITH_DATA = "with-data";
    /** I6: {@code with-data}, or a period of years, months and days. */
    private static final Pattern PERIOD = Pattern.compile("^P(\\d+Y)?(\\d+M)?(\\d+D)?$");
    private static final LocalDate FROM = LocalDate.of(2000, 1, 1);

    /**
     * @throws IllegalArgumentException the text is neither {@code with-data} nor a period of years, months and days, or the
     *                                  period is longer than {@value #MAX_YEARS} years
     */
    public static AuditRetention parse(String text) {
        if (WITH_DATA.equals(text)) {
            return new AuditRetention(null);
        }
        if (text == null || "P".equals(text) || !PERIOD.matcher(text).matches()) {
            throw new IllegalArgumentException("audit retention is with-data or a period such as P2Y");
        }
        Period period;
        try {
            period = Period.parse(text);
        } catch (java.time.format.DateTimeParseException | ArithmeticException e) {
            throw new IllegalArgumentException("audit retention is with-data or a period such as P2Y", e);
        }
        if (tooLong(period)) {
            throw new IllegalArgumentException(TOO_LONG);
        }
        return new AuditRetention(period);
    }

    /** True when the text is written as a period (years, months, days) that is longer than {@value #MAX_YEARS} years. */
    public static boolean overMax(String text) {
        if (text == null || "P".equals(text) || !PERIOD.matcher(text).matches()) {
            return false;
        }
        try {
            return tooLong(Period.parse(text));
        } catch (java.time.format.DateTimeParseException | ArithmeticException e) {
            return true;
        }
    }

    private static boolean tooLong(Period period) {
        try {
            return FROM.plus(period).isAfter(FROM.plusYears(MAX_YEARS));
        } catch (java.time.DateTimeException | ArithmeticException e) {
            return true;
        }
    }

    /** True when the audit streams go with the tenant's data. */
    public boolean withData() {
        return period == null;
    }

    /** The value on the wire and in the database. */
    public String json() {
        return withData() ? WITH_DATA : period.toString();
    }
}

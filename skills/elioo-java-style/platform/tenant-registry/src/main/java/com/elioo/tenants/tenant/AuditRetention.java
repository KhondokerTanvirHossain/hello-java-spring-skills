package com.elioo.tenants.tenant;

import java.time.Period;
import java.util.regex.Pattern;

/**
 * What happens to a tenant's audit streams when it is removed (R6): {@code with-data} (they go with the tenant's
 * data) or an ISO-8601 period such as {@code P2Y}, counted from the removal. A null period is {@code with-data}.
 */
public record AuditRetention(Period period) {

    private static final String WITH_DATA = "with-data";
    /** I6: {@code with-data}, or a period of years, months and days. */
    private static final Pattern PERIOD = Pattern.compile("^P(\\d+Y)?(\\d+M)?(\\d+D)?$");

    /**
     * @throws IllegalArgumentException the text is neither {@code with-data} nor a period of years, months and days
     */
    public static AuditRetention parse(String text) {
        if (WITH_DATA.equals(text)) {
            return new AuditRetention(null);
        }
        if (text == null || "P".equals(text) || !PERIOD.matcher(text).matches()) {
            throw new IllegalArgumentException("audit retention is with-data or a period such as P2Y");
        }
        try {
            return new AuditRetention(Period.parse(text));
        } catch (java.time.format.DateTimeParseException | ArithmeticException e) {
            throw new IllegalArgumentException("audit retention is with-data or a period such as P2Y", e);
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

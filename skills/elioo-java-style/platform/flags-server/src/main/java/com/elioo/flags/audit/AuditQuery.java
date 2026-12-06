package com.elioo.flags.audit;

import java.time.LocalDate;

/**
 * A filter for the audit page. {@code target} is a literal "contains" match, {@code actor} an exact
 * match, {@code from} and {@code to} are UTC dates, both inclusive. A null (or blank) filter is
 * ignored; {@code page} counts from 0.
 */
public record AuditQuery(String target, String actor, LocalDate from, LocalDate to, int page) {

    /** Rows per page. */
    public static final int PAGE_SIZE = 50;
}

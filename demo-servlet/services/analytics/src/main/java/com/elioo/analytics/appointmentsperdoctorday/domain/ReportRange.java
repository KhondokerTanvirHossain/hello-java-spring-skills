package com.elioo.analytics.appointmentsperdoctorday.domain;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

import com.elioo.analytics.core.util.exception.AppException;
import com.elioo.analytics.core.validation.ErrorCode;

/**
 * The days a report covers, both ends included (P52). Always valid (decided: D5, D6): {@link #of} refuses a
 * missing end, a {@code from} after the {@code to} and a span over {@value #MAX_DAYS} days, a leap year, so one
 * request never scans more than a year of rows.
 */
public final class ReportRange {

    /** The longest span, in days, both ends included. */
    public static final int MAX_DAYS = 366;

    private final LocalDate from;
    private final LocalDate to;

    private ReportRange(LocalDate from, LocalDate to) {
        this.from = from;
        this.to = to;
    }

    /**
     * The range from one day to another, both included; refuses a missing end, a {@code from} after the
     * {@code to} and a span over {@value #MAX_DAYS} days with {@code FIELD_INVALID}.
     */
    public static ReportRange of(LocalDate from, LocalDate to) {
        if (from == null || to == null) {
            throw new AppException(ErrorCode.FIELD_INVALID, "A report range has a from and a to");
        }
        if (from.isAfter(to)) {
            throw new AppException(ErrorCode.FIELD_INVALID, "The from of a report range is not after its to");
        }
        if (ChronoUnit.DAYS.between(from, to) + 1 > MAX_DAYS) {
            throw new AppException(ErrorCode.FIELD_INVALID, "A report range spans at most " + MAX_DAYS + " days");
        }
        return new ReportRange(from, to);
    }

    /** The first day. */
    public LocalDate from() {
        return from;
    }

    /** The last day. */
    public LocalDate to() {
        return to;
    }

    @Override
    public String toString() {
        return "ReportRange[" + from + ".." + to + "]";
    }
}

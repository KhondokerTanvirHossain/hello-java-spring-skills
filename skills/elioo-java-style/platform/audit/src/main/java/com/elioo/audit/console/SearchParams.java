package com.elioo.audit.console;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Reads the console's search form (GUIDE §17). A blank value is no filter; a value that does not fit its
 * field is remembered by the field's name, and {@link #check()} refuses them all at once, naming the fields
 * and never a value (a value can be personal data).
 */
final class SearchParams {

    /** Page numbers are capped: a deep OFFSET reads and drops every row before it. */
    static final int MAX_PAGE = 1000;
    private static final Pattern TYPE_NAME = Pattern.compile("[A-Za-z0-9_.:-]{1,80}");
    private static final Pattern TEXT = Pattern.compile("\\P{Cntrl}{1,200}");
    private static final Pattern IPV4 = Pattern.compile("(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})");
    private static final Pattern IPV6 = Pattern.compile("[0-9A-Fa-f:.]{2,45}");

    private final Map<String, String> params;
    private final List<String> invalid = new ArrayList<>();

    SearchParams(Map<String, String> params) {
        this.params = params;
    }

    private String value(String name) {
        String value = params.get(name);
        return value == null || value.isBlank() ? null : value.strip();
    }

    UUID uuid(String name) {
        String value = value(name);
        if (value == null) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            invalid.add(name);
            return null;
        }
    }

    String typeName(String name) {
        return matching(name, TYPE_NAME);
    }

    String text(String name) {
        return matching(name, TEXT);
    }

    private String matching(String name, Pattern pattern) {
        String value = value(name);
        if (value == null) {
            return null;
        }
        if (!pattern.matcher(value).matches()) {
            invalid.add(name);
            return null;
        }
        return value;
    }

    /** An IPv4 or IPv6 address literal; nothing is ever resolved. */
    String address(String name) {
        String value = value(name);
        if (value == null) {
            return null;
        }
        if (!isAddress(value)) {
            invalid.add(name);
            return null;
        }
        return value;
    }

    private static boolean isAddress(String value) {
        var v4 = IPV4.matcher(value);
        if (v4.matches()) {
            for (int group = 1; group <= 4; group++) {
                if (Integer.parseInt(v4.group(group)) > 255) {
                    return false;
                }
            }
            return true;
        }
        if (value.indexOf(':') < 0 || !IPV6.matcher(value).matches()) {
            return false;
        }
        try {
            // A string with a colon is parsed as an IPv6 literal and never looked up.
            InetAddress.getByName(value);
            return true;
        } catch (UnknownHostException e) {
            return false;
        }
    }

    /**
     * A date ({@code 2026-12-01}, the start of that day, or for an upper bound the start of the next), a time
     * without a zone ({@code 2026-12-01T10:00}) or an instant ({@code 2026-12-01T10:00:00Z}); all UTC.
     */
    Instant instant(String name, boolean upperBound) {
        String value = value(name);
        if (value == null) {
            return null;
        }
        try {
            if (value.length() == 10) {
                LocalDate day = LocalDate.parse(value);
                return (upperBound ? day.plusDays(1) : day).atStartOfDay(ZoneOffset.UTC).toInstant();
            }
            if (value.endsWith("Z") || value.contains("+") || value.lastIndexOf('-') > 9) {
                return Instant.parse(value);
            }
            return LocalDateTime.parse(value).toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException e) {
            invalid.add(name);
            return null;
        }
    }

    int page() {
        String value = value("page");
        if (value == null) {
            return 0;
        }
        try {
            int page = Integer.parseInt(value);
            if (page >= 0 && page <= MAX_PAGE) {
                return page;
            }
        } catch (NumberFormatException e) {
            // falls through: named below
        }
        invalid.add("page");
        return 0;
    }

    /** A range whose start is after its end is wrong in both. */
    void range(Instant from, Instant to) {
        if (from != null && to != null && !from.isBefore(to)) {
            invalid.add("from");
            invalid.add("to");
        }
    }

    /** @throws InvalidSearchException with the names of the fields that did not fit, in the order read */
    void check() {
        if (!invalid.isEmpty()) {
            throw new InvalidSearchException(invalid.stream().distinct().toList());
        }
    }
}

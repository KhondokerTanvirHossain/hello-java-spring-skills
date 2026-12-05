package com.elioo.appointment.core.messaging;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * An event's {@code change} (spec §5.1): {@code CREATED}, {@code UPDATED}, {@code DELETED}, or an
 * entity-specific word a consumer may care about ({@code CANCELLED}, {@code RESCHEDULED}),
 * documented per topic. A value, not an enum, so a slice adds its words without touching the kit.
 */
public final class ChangeType {

    private static final Pattern WORD = Pattern.compile("^[A-Z][A-Z_]{1,31}$");

    public static final ChangeType CREATED = new ChangeType("CREATED");
    public static final ChangeType UPDATED = new ChangeType("UPDATED");
    public static final ChangeType DELETED = new ChangeType("DELETED");

    private final String value;

    private ChangeType(String value) {
        this.value = value;
    }

    /** The change named {@code value}: upper case and underscores, 2 to 32 characters. */
    public static ChangeType of(String value) {
        if (value == null || !WORD.matcher(value).matches()) {
            throw new IllegalArgumentException("A change is 2 to 32 upper-case letters or underscores");
        }
        return new ChangeType(value);
    }

    public String value() {
        return value;
    }

    /** Whether this change deletes the entity: its event has no data and a tombstone follows. */
    public boolean isDeleted() {
        return DELETED.value.equals(value);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ChangeType that && value.equals(that.value);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(value);
    }

    @Override
    public String toString() {
        return value;
    }
}

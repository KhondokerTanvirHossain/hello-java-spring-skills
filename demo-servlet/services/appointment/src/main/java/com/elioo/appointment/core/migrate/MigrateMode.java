package com.elioo.appointment.core.migrate;

import java.util.Locale;
import java.util.Optional;

/**
 * The run mode {@code --elioo.migrate=<mode>} starts (P51): {@code deploy} applies the changelogs and
 * exits; {@code watch} does the same, then stays up for new tenants (tenancy only).
 */
public enum MigrateMode {

    DEPLOY,
    WATCH;

    /**
     * @param value the property's value; blank or missing means a normal run
     * @return the mode, or empty when there is none
     * @throws IllegalArgumentException any other value; the message never repeats it
     */
    public static Optional<MigrateMode> of(String value) {
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        return switch (value.strip().toLowerCase(Locale.ROOT)) {
            case "deploy" -> Optional.of(DEPLOY);
            case "watch" -> Optional.of(WATCH);
            default -> throw new IllegalArgumentException("elioo.migrate must be deploy or watch");
        };
    }
}

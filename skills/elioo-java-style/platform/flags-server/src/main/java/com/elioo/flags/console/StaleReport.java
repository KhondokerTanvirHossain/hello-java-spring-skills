package com.elioo.flags.console;

import java.time.Instant;
import java.util.List;

/**
 * The flags the stale page lists (§5.5), in three groups. An {@link Entry} is a feature or a
 * property; {@code service} and {@code lastRegisteredAt} are null when no service ever registered it.
 */
public record StaleReport(List<Entry> notRegisteredRecently, List<Entry> neverRegistered,
        List<Entry> releasedRouteOff) {

    /** @param kind {@code FEATURE} or {@code PROPERTY}; @param consoleLink the console tab that shows it */
    public record Entry(String uid, String kind, String service, Instant lastRegisteredAt, String consoleLink) {
    }
}

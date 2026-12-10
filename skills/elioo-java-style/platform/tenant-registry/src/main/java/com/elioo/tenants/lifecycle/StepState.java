package com.elioo.tenants.lifecycle;

import java.util.Locale;

/** Where one step stands. */
public enum StepState {

    PENDING,
    RUNNING,
    WAITING,
    DONE,
    FAILED,
    SKIPPED;

    /** The name in the database: lower case. */
    public String json() {
        return name().toLowerCase(Locale.ROOT);
    }

    /**
     * The state of this name.
     *
     * @throws IllegalArgumentException the name is not a state
     */
    public static StepState of(String json) {
        return valueOf(json.toUpperCase(Locale.ROOT));
    }
}

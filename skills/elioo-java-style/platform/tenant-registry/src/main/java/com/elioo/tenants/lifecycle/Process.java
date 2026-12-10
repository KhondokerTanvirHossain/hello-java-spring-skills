package com.elioo.tenants.lifecycle;

import java.util.Locale;

/** The two processes of a tenant's life that run as recorded steps (T§5.6). */
public enum Process {

    PROVISION,
    OFFBOARD;

    /** The name in the database: lower case. */
    public String json() {
        return name().toLowerCase(Locale.ROOT);
    }

    /**
     * The process of this name.
     *
     * @throws IllegalArgumentException the name is not a process
     */
    public static Process of(String json) {
        return valueOf(json.toUpperCase(Locale.ROOT));
    }
}

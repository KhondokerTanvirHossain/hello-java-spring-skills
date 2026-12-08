package com.elioo.tenants.lifecycle;

import java.util.List;

/** The steps of each process, in order (T§5.6). */
public final class Processes {

    public static final List<String> PROVISION = List.of("identity", "database", "migrate", "seed-flags", "seed-admin", "activate");
    public static final List<String> OFFBOARD = List.of("export", "handover", "grace", "drop-database", "delete-identity",
            "delete-flags", "delete-audit-with-data", "mark-removed", "delete-audit-after-retention");

    private Processes() {
    }

    /** The steps of the process, in order. */
    public static List<String> of(Process process) {
        return process == Process.PROVISION ? PROVISION : OFFBOARD;
    }
}

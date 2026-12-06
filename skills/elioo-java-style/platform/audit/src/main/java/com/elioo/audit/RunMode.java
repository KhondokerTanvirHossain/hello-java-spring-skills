package com.elioo.audit;

import java.util.Arrays;
import java.util.List;

/**
 * What one start of the audit image does (GUIDE §17). The service runs by default; every other mode
 * is a one-shot run of the same image, selected by one command-line flag, that does its work and
 * exits with the runner's code:
 * <ul>
 *   <li>{@code --elioo.audit.migrate}: Liquibase, as the migration owner;</li>
 *   <li>{@code --elioo.audit.retention-run}: partitions, retention and anchors, as the owner;</li>
 *   <li>{@code --elioo.audit.export=<file>}: an export to a file;</li>
 *   <li>{@code --elioo.audit.verify}: the hash chains against the database and the digests.</li>
 * </ul>
 */
public enum RunMode {

    SERVICE,
    MIGRATE,
    RETENTION,
    EXPORT,
    VERIFY;

    private static final String PREFIX = "--elioo.audit.";

    /**
     * The mode the arguments select.
     *
     * @throws IllegalArgumentException two different modes are asked for at once
     */
    public static RunMode from(String[] args) {
        List<RunMode> asked = Arrays.stream(args).map(RunMode::of).filter(mode -> mode != SERVICE).distinct().toList();
        if (asked.size() > 1) {
            throw new IllegalArgumentException("Only one run mode at a time, got " + asked);
        }
        return asked.isEmpty() ? SERVICE : asked.getFirst();
    }

    private static RunMode of(String arg) {
        if (arg.equals(PREFIX + "migrate")) {
            return MIGRATE;
        }
        if (arg.equals(PREFIX + "retention-run")) {
            return RETENTION;
        }
        if (arg.startsWith(PREFIX + "export=")) {
            return EXPORT;
        }
        if (arg.equals(PREFIX + "verify")) {
            return VERIFY;
        }
        return SERVICE;
    }

    /** True for every mode but the service: no web server, no listener, and the process exits when done. */
    public boolean oneShot() {
        return this != SERVICE;
    }

    /** True for the modes that hold the migration owner's credentials. */
    public boolean asOwner() {
        return this == MIGRATE || this == RETENTION;
    }
}

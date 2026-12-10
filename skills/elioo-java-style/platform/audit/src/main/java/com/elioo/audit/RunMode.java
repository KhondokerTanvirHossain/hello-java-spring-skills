package com.elioo.audit;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * What one start of the audit image does (GUIDE §17). The service runs by default; every other mode
 * is a one-shot run of the same image, selected by one command-line flag, that does its work and
 * exits with the runner's code:
 * <ul>
 *   <li>{@code --elioo.audit.migrate}: Liquibase, as the migration owner;</li>
 *   <li>{@code --elioo.audit.retention-run}: partitions, retention and anchors, as the owner;</li>
 *   <li>{@code --elioo.audit.export=<what>}: an export to a file;</li>
 *   <li>{@code --elioo.audit.verify}: the hash chains against the database and the digests;</li>
 *   <li>{@code --elioo.audit.tenant-export=<slug>}: one tenant's rows and their verification, as a zip in a file.</li>
 * </ul>
 */
public enum RunMode {

    SERVICE,
    MIGRATE,
    RETENTION,
    EXPORT,
    VERIFY,
    TENANT_EXPORT;

    private static final String PREFIX = "--elioo.audit.";
    private static final Set<String> MODE_NAMES = Set.of("migrate", "retention-run", "verify", "export", "tenant-export", "run-mode");

    /**
     * The mode the command-line arguments select. Only arguments count: a property or an environment variable
     * never starts a one-shot run. An argument that looks like a mode flag but is not one ({@code
     * --elioo.audit.migrate=true}, a bare {@code --elioo.audit.retention}) is refused rather than ignored, so
     * a mistyped job never turns into a web service that runs forever and does nothing.
     *
     * @throws UsageException two different modes are asked for at once, or an argument is a near-miss;
     *                                  the message names the argument's name, never its value
     */
    public static RunMode from(String[] args) {
        List<RunMode> asked = Arrays.stream(args).map(RunMode::of).filter(mode -> mode != SERVICE).distinct().toList();
        if (asked.size() > 1) {
            throw new UsageException("Only one run mode at a time, got " + asked);
        }
        return asked.isEmpty() ? SERVICE : asked.getFirst();
    }

    private static RunMode of(String arg) {
        if (!arg.startsWith(PREFIX)) {
            return SERVICE;
        }
        int equals = arg.indexOf('=');
        String name = equals < 0 ? arg.substring(PREFIX.length()) : arg.substring(PREFIX.length(), equals);
        boolean valued = equals >= 0;
        if (name.equals("export") && valued) {
            return EXPORT;
        }
        if (name.equals("tenant-export") && valued) {
            return TENANT_EXPORT;
        }
        if (!valued && name.equals("migrate")) {
            return MIGRATE;
        }
        if (!valued && name.equals("retention-run")) {
            return RETENTION;
        }
        if (!valued && name.equals("verify")) {
            return VERIFY;
        }
        // Every setting of this service has a value; a bare flag is a mistyped mode, and so is a value on a
        // mode flag, or a run-mode given by hand (only the entry point sets it).
        if (!valued || MODE_NAMES.contains(name)) {
            throw new UsageException("Not a run mode flag: " + PREFIX + name
                    + " (flags: --elioo.audit.migrate, --elioo.audit.retention-run, --elioo.audit.verify,"
                    + " --elioo.audit.export=<what>, --elioo.audit.tenant-export=<slug>)");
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

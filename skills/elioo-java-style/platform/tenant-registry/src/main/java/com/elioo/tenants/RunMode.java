package com.elioo.tenants;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * What one start of the registry image does (GUIDE §17). The service runs by default; the migrate mode is a
 * one-shot run of the same image, selected by one command-line flag, that does its work and exits with the
 * runner's code:
 * <ul>
 *   <li>{@code --elioo.tenant-registry.migrate}: Liquibase, as the migration owner.</li>
 * </ul>
 */
public enum RunMode {

    SERVICE,
    MIGRATE;

    private static final String PREFIX = "--elioo.tenant-registry.";
    private static final Set<String> MODE_NAMES = Set.of("migrate", "run-mode");

    /**
     * The mode the command-line arguments select. Only arguments count: a property or an environment variable
     * never starts a one-shot run. An argument that looks like a mode flag but is not one ({@code
     * --elioo.tenant-registry.migrate=true}, a bare {@code --elioo.tenant-registry.migrat}) is refused rather than
     * ignored, so a mistyped job never turns into a web service that runs forever and does nothing.
     *
     * @throws UsageException two different modes are asked for at once, or an argument is a near-miss;
     *                        the message names the argument's name, never its value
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
        if (!valued && name.equals("migrate")) {
            return MIGRATE;
        }
        // Every setting of this service has a value; a bare flag is a mistyped mode, and so is a value on a
        // mode flag, or a run-mode given by hand (only the entry point sets it).
        if (!valued || MODE_NAMES.contains(name)) {
            throw new UsageException("Not a run mode flag: " + PREFIX + name + " (flag: --elioo.tenant-registry.migrate)");
        }
        return SERVICE;
    }

    /** True for every mode but the service: no web server, no listener, and the process exits when done. */
    public boolean oneShot() {
        return this != SERVICE;
    }

    /** True for the modes that hold the migration owner's credentials. */
    public boolean asOwner() {
        return this == MIGRATE;
    }
}

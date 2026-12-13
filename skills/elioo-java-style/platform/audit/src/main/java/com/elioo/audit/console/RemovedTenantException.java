package com.elioo.audit.console;

/**
 * A console action about a tenant that was removed whole (T§5.7): nothing of it was written or read. Its refusal is
 * already a row of the {@code console} stream ({@link ConsoleAuditor#record(ConsoleAuditor.Action, String, String,
 * java.util.List, java.util.UUID, java.util.Map)}), so whoever catches it records nothing more: a page answers 403 with
 * the refused page, a sign-in fails.
 */
public class RemovedTenantException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public RemovedTenantException() {
        super("the tenant was removed");
    }
}

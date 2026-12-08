package com.elioo.tenants;

/**
 * The command line is wrong (exit {@link TenantRegistryApplication#USAGE_ERROR}). {@link #describe()} names the
 * argument, never its value: a value can be a secret.
 */
public class UsageException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    private final String description;

    public UsageException(String description) {
        super(description);
        this.description = description;
    }

    /** One line for the operator: which argument is wrong. */
    public String describe() {
        return description;
    }
}

package com.elioo.appointment.core.messaging;

/**
 * A record a consumer of a service with tenancy cannot place (P51, T§5.7): its {@code tenant-id} header is missing, or
 * is not a tenant slug. Every write of such a service is a tenant's, so the record could only be applied in the wrong
 * tenant or in none: it is never retried, and goes to the dead-letter topic at its first attempt ({@link DeadLetters}).
 * The message names the header, never its value (D17).
 */
public class MissingTenantException extends RuntimeException {

    public MissingTenantException() {
        super("The record's " + CloudEventHeaders.TENANT_ID + " header is missing or not a tenant slug");
    }

    /**
     * A record refused for another reason that it cannot be placed in a tenant; dead-lettered the same way. The message
     * names the reason, never a value.
     */
    protected MissingTenantException(String message) {
        super(message);
    }
}

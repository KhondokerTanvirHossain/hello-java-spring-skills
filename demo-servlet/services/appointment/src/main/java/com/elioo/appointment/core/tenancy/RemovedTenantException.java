package com.elioo.appointment.core.tenancy;

import com.elioo.appointment.core.messaging.MissingTenantException;

/**
 * A record for a tenant the directory holds as {@code removed} (P51): the tenant will never be served again, so the
 * record is never retried (as a tenant the directory does not hold yet is, {@code TENANT_NOT_READY}) and goes to the
 * dead-letter topic at its first attempt, as a record without a tenant does. The message names no tenant (D17).
 */
public class RemovedTenantException extends MissingTenantException {

    public RemovedTenantException() {
        super("The record's tenant is removed");
    }
}

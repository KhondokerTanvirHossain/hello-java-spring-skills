package com.elioo.appointment.core.tenancy;

import com.elioo.appointment.core.messaging.MissingTenantException;

/**
 * A record whose key names a tenant ({@code <slug>:<uuid>}, an {@code EventKey}) other than its {@code tenant-id} header
 * (P51): one of the two is wrong, and applying it in either tenant could write into the wrong one, so it is never retried
 * and goes to the dead-letter topic at its first attempt. A key of any other form is not compared. The message names
 * neither tenant (D17).
 */
public class TenantKeyMismatchException extends MissingTenantException {

    public TenantKeyMismatchException() {
        super("The record's key names another tenant than its tenant-id header");
    }
}

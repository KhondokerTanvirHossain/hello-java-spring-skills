package com.elioo.appointment.core.tenancy;

/**
 * A {@code platform.tenant.v1} value the kit cannot read (R17). The message names the field at fault and never a value
 * (D17, P32): a record is data of a tenant, and a log line or an error body must not carry it.
 */
public class InvalidTenantRecordException extends RuntimeException {

    private final String field;

    public InvalidTenantRecordException(String field) {
        super("Invalid tenant record: " + field);
        this.field = field;
    }

    /** The field at fault, {@code record} when the value is not a JSON object at all. */
    public String field() {
        return field;
    }
}

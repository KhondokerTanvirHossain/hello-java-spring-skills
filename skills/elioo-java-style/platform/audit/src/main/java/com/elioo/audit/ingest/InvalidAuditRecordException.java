package com.elioo.audit.ingest;

/**
 * A record's value is not an audit event the service may store (GUIDE §17): not JSON, a repeated key,
 * a missing or malformed field, or an actor type a service may not claim. Never transient: the record
 * is quarantined after its attempts. The message names the field and the rule, never a value.
 */
public class InvalidAuditRecordException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public InvalidAuditRecordException(String message) {
        super(message);
    }
}

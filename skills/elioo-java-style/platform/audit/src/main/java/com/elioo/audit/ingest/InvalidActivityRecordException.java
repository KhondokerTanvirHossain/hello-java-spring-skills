package com.elioo.audit.ingest;

/**
 * An activity record's value is not one the table could hold (GUIDE §17): not JSON, a repeated key, a
 * missing or malformed field, or a value past its bound. The listener drops the record and counts it;
 * it is never retried. The message names the field and the rule, never a value.
 */
public class InvalidActivityRecordException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public InvalidActivityRecordException(String message) {
        super(message);
    }
}

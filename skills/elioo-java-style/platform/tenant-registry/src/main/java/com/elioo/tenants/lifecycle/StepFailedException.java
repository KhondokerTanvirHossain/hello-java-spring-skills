package com.elioo.tenants.lifecycle;

/**
 * A step's own failure, with a message written for the record: it never holds a secret. The runner stores
 * {@link StepErrors#describe} of it.
 */
public class StepFailedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public StepFailedException(String message) {
        super(message);
    }

    public StepFailedException(String message, Throwable cause) {
        super(message, cause);
    }
}

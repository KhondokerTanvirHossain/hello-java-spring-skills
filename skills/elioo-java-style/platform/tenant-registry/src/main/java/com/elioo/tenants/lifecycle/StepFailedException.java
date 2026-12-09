package com.elioo.tenants.lifecycle;

/**
 * A step's own failure, with a message written for the record: it never holds a secret. The runner stores
 * {@link StepErrors#describe} of it.
 */
public class StepFailedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String reason;

    public StepFailedException(String reason) {
        super(reason);
        this.reason = reason;
    }

    public StepFailedException(String reason, Throwable cause) {
        super(reason, cause);
        this.reason = reason;
    }

    /** The text the step wrote for the record. */
    public String reason() {
        return reason;
    }
}

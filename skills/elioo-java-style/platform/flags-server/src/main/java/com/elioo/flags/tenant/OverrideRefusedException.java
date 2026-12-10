package com.elioo.flags.tenant;

/**
 * A tenant's override the flags server refuses: a bad slug, a null value, an unknown feature or a name too long. The reason is
 * written by {@link TenantOverrides} (feature names and the rule, no value), so it can reach the response.
 */
public class OverrideRefusedException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    private final String reason;

    OverrideRefusedException(String reason) {
        super(reason);
        this.reason = reason;
    }

    /** What was refused and the rule, for the response. */
    public String reason() {
        return reason;
    }
}

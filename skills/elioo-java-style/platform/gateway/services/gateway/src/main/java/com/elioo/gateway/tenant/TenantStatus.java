package com.elioo.gateway.tenant;

import java.util.Locale;
import java.util.Optional;

/** Where a tenant is in its life, as the registry publishes it. */
public enum TenantStatus {
    PROVISIONING,
    ACTIVE,
    SUSPENDED,
    OFFBOARDING,
    REMOVED;

    /** The spelling on the wire: the lower-case name. */
    public String wire() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** The status for a wire value; exact match, lower case only. */
    public static Optional<TenantStatus> fromWire(String s) {
        for (TenantStatus status : values()) {
            if (status.wire().equals(s)) {
                return Optional.of(status);
            }
        }
        return Optional.empty();
    }
}

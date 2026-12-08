package com.elioo.gateway.tenant;

import java.util.Optional;

/** How a tenant's callers are told apart: by realm, by organization, or by API client. */
public enum TenantMode {
    REALM("realm"),
    ORGANIZATION("organization"),
    API_CLIENT("api-client");

    private final String wire;

    TenantMode(String wire) {
        this.wire = wire;
    }

    /** The spelling on the wire and in the {@code tenant_mode} claim. */
    public String wire() {
        return wire;
    }

    /** The mode for a wire value; exact match, lower case only. */
    public static Optional<TenantMode> fromWire(String s) {
        for (TenantMode mode : values()) {
            if (mode.wire.equals(s)) {
                return Optional.of(mode);
            }
        }
        return Optional.empty();
    }
}

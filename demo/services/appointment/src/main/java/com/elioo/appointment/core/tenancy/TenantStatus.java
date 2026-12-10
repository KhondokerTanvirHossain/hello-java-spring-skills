package com.elioo.appointment.core.tenancy;

import java.util.Locale;
import java.util.Optional;

/** A tenant's lifecycle state in {@code platform.tenant.v1}; its JSON form is lower case. */
public enum TenantStatus {
    PROVISIONING, ACTIVE, SUSPENDED, OFFBOARDING, REMOVED;

    /** The state whose JSON form is {@code value}; empty for any other text. */
    public static Optional<TenantStatus> of(String value) {
        for (TenantStatus status : values()) {
            if (status.json().equals(value)) {
                return Optional.of(status);
            }
        }
        return Optional.empty();
    }

    /** The JSON form: the name in lower case. */
    public String json() {
        return name().toLowerCase(Locale.ROOT);
    }
}

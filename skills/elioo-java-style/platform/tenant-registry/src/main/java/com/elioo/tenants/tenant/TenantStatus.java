package com.elioo.tenants.tenant;

import java.util.Locale;

/** Where a tenant is in its life (contract, T§5.5). */
public enum TenantStatus {

    PROVISIONING,
    ACTIVE,
    SUSPENDED,
    OFFBOARDING,
    REMOVED;

    /** The status's name on the wire and in the database: lower case. */
    public String json() {
        return name().toLowerCase(Locale.ROOT);
    }

    /**
     * The status of this name.
     *
     * @throws IllegalArgumentException the name is not a status
     */
    public static TenantStatus of(String json) {
        try {
            return valueOf(json.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new IllegalArgumentException("not a tenant status", e);
        }
    }

    /**
     * Whether a tenant in this status may move to {@code next}: provisioning to active or offboarding, active to
     * suspended or offboarding, suspended to active or offboarding, offboarding to removed. Removed is the end.
     */
    public boolean canMoveTo(TenantStatus next) {
        return switch (this) {
            case PROVISIONING -> next == ACTIVE || next == OFFBOARDING;
            case ACTIVE -> next == SUSPENDED || next == OFFBOARDING;
            case SUSPENDED -> next == ACTIVE || next == OFFBOARDING;
            case OFFBOARDING -> next == REMOVED;
            case REMOVED -> false;
        };
    }
}

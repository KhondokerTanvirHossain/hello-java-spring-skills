package com.elioo.appointment.core.flags;

import java.util.Optional;

import lombok.extern.slf4j.Slf4j;

/**
 * The ff4j property that switches one feature for one tenant (P51, R11): {@code tenant.<slug>.<feature>} holding
 * {@code true} or {@code false}. The flags server writes it; {@link FlagEngine} reads it from the snapshot's properties.
 */
@Slf4j
public final class TenantFlagProperty {

    private static final String PREFIX = "tenant.";

    private TenantFlagProperty() {
    }

    /** The property's name: {@code tenant.<slug>.<feature>}. */
    public static String name(String tenantId, String feature) {
        return PREFIX + tenantId + "." + feature;
    }

    /**
     * The value as a boolean: {@code true} or {@code false}, in any case. Anything else is empty, so the global state
     * applies; the DEBUG line names no value.
     */
    public static Optional<Boolean> parse(String value) {
        if ("true".equalsIgnoreCase(value)) {
            return Optional.of(true);
        }
        if ("false".equalsIgnoreCase(value)) {
            return Optional.of(false);
        }
        log.debug("Tenant flag value is not true or false, the global state applies");
        return Optional.empty();
    }
}

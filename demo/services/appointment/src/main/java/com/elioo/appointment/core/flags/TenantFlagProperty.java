package com.elioo.appointment.core.flags;

import java.util.Optional;

import lombok.extern.slf4j.Slf4j;

/**
 * The ff4j property that switches one feature for one tenant (P51, R11): {@code tenant.<slug>.<feature>} holding
 * {@code true} or {@code false}. The flags server writes it; {@link FlagDocument#forService} keeps it for a feature
 * of the service, {@code FlagsProperties.localFlags} reads it as a property, and {@code FlagEngine} reads it from the
 * snapshot's properties. This class is the one place that knows the name's shape. (Plain names, not links: the flags
 * server's contract test holds a copy of this class without those two.)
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

    /** Whether the name is in the overrides' namespace: it starts with {@code tenant.}. */
    public static boolean isOverride(String name) {
        return name != null && name.startsWith(PREFIX);
    }

    /**
     * The feature an override names: {@code meds.rounding} of {@code tenant.beta.meds.rounding}. A slug holds no dot,
     * so the feature is everything after the slug's dot. Empty for any other name, or one with no slug or feature.
     */
    public static Optional<String> featureOf(String name) {
        if (!isOverride(name)) {
            return Optional.empty();
        }
        int dot = name.indexOf('.', PREFIX.length());
        if (dot <= PREFIX.length() || dot == name.length() - 1) {
            return Optional.empty();
        }
        return Optional.of(name.substring(dot + 1));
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

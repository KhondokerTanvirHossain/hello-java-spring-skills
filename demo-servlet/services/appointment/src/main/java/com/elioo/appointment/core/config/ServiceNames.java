package com.elioo.appointment.core.config;

import java.util.Set;

/**
 * The names a service may not take ({@code spring.application.name}): {@code platform} and {@code tenant} (P51). A
 * service's name starts its topics ({@code <service>.<entity>.v1}) and its flags' properties ({@code <service>.*}),
 * so a service named {@code platform} would write topics the tenant interceptor takes for the platform's own
 * ({@code platform.*}, passed with no tenant check), and one named {@code tenant} would put its properties in the
 * namespace of the tenant flag overrides ({@code tenant.<slug>.<feature>}). Refused at start-up by the flags
 * configuration ({@code FeatureFlagsConfig}) and, in a service with tenancy, by {@code TenancyStartupCheck}.
 *
 * <p>{@code platform/tenant-registry}'s {@code RegistryProperties} holds a hand copy of {@link #REFUSAL}'s text
 * and must stay equal to it.
 */
public final class ServiceNames {

    /** The reserved names. */
    public static final Set<String> RESERVED = Set.of("platform", "tenant");

    /** Why a reserved name is refused; names the setting, never its value. */
    public static final String REFUSAL = "spring.application.name must not be platform or tenant"
            + " (the platform's topics and the tenant flag overrides)";

    private ServiceNames() {
    }

    /** Whether {@code service} is a {@link #RESERVED} name. */
    public static boolean isReserved(String service) {
        return service != null && RESERVED.contains(service);
    }

    /**
     * {@code service}, when it is not reserved.
     *
     * @throws IllegalStateException when it is; the message is {@link #REFUSAL}
     */
    public static String requireUsable(String service) {
        if (isReserved(service)) {
            throw new IllegalStateException(REFUSAL);
        }
        return service;
    }
}

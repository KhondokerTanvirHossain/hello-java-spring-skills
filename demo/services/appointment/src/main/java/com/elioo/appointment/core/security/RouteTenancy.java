package com.elioo.appointment.core.security;

import java.util.Collection;
import java.util.List;

/**
 * The route-level rules of multi-tenancy (P51, R4), read by {@link RouteRoleCheck} at start-up. The
 * base kit declares it and the tenancy layer implements it, so a service without the layer has no
 * such bean and its check is unchanged.
 */
public interface RouteTenancy {

    /**
     * Each {@code /api} pattern that breaks R4, with its reason: {@code "<pattern> (neither|both|public tenant route)"};
     * and each platform pattern matching no route: {@code "<pattern> (matches no route)"}. Empty when all is well.
     */
    List<String> offending(Collection<String> patterns);
}

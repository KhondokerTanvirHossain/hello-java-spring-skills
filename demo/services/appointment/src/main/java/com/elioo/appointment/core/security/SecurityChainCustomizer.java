package com.elioo.appointment.core.security;

import org.springframework.security.config.web.server.ServerHttpSecurity;

/**
 * A layer's hook into the security chain: every bean of this type is applied by {@link SecurityConfig} after the
 * {@link CallerContextFilter} and the revocation check are in, so it can add a filter that needs the caller (the
 * tenant admission of the tenancy layer, P51). With no bean the chain is unchanged.
 */
@FunctionalInterface
public interface SecurityChainCustomizer {

    /**
     * Adds to the chain, for example {@code http.addFilterAfter(filter, SecurityWebFiltersOrder.AUTHENTICATION)}: a
     * filter added after the caller filter runs after it, because filters of one order keep the order they were added in.
     */
    void customize(ServerHttpSecurity http);
}

package com.elioo.flags.audit;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Who is acting (§5.7). A registration binds its service with {@link #BOUND} around its writes;
 * otherwise the actor is the signed-in console user, and outside any request it is the server.
 */
public record Actor(String name, ActorType type) {

    /** Bound by the registration for the length of its transaction; wins over the signed-in user. */
    public static final ScopedValue<Actor> BOUND = ScopedValue.newInstance();

    public static final Actor SYSTEM = new Actor("system", ActorType.SYSTEM);

    /** The service that registered, as {@code registration:<service>}. */
    public static Actor registration(String service) {
        return new Actor("registration:" + service, ActorType.REGISTRATION);
    }

    /** The tenant registry, when it writes a tenant's overrides through the API. */
    public static Actor tenantRegistry() {
        return new Actor("tenant-registry", ActorType.SYSTEM);
    }

    /** The bound actor; else the authenticated, non-anonymous console user; else {@link #SYSTEM}. */
    public static Actor current() {
        if (BOUND.isBound()) {
            return BOUND.get();
        }
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken)
                && authentication.getName() != null) {
            return new Actor(authentication.getName(), ActorType.USER);
        }
        return SYSTEM;
    }
}

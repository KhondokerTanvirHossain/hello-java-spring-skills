package com.elioo.appointment.core.security;

import java.util.Set;

/**
 * Who is calling (GUIDE §6, decided: D4): the verified subject and its roles. Controllers receive
 * it as a parameter, use cases take it, and unit tests simply build one: no security needed.
 * Identity always comes from here, never from a path or body.
 */
public record Caller(String userId, Set<String> roles) {

    public Caller {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("A caller has a userId");
        }
        roles = roles == null ? Set.of() : Set.copyOf(roles);
    }

    public boolean hasRole(String role) {
        return roles.contains(role);
    }
}

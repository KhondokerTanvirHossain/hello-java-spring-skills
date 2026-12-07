package com.elioo.appointment.core.security;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Reads a caller's roles from a token's claims (GUIDE §6, decided: D4). The provider decides where
 * the roles sit, so the service names the place: a claim name ({@code roles}) or a dotted path
 * ({@code realm_access.roles}).
 */
public final class RolesClaim {

    private RolesClaim() {
    }

    /**
     * The normalised roles at the path. A missing path, a value that is not a list, or a middle
     * segment that is not an object is no roles, never an error; items that are not strings, and
     * blanks, are skipped.
     */
    public static Set<String> read(Map<String, ?> claims, String path) {
        Object current = claims;
        for (String segment : path.split("\\.")) {
            if (!(current instanceof Map<?, ?> map)) {
                return Set.of();
            }
            current = map.get(segment);
        }
        if (!(current instanceof Collection<?> items)) {
            return Set.of();
        }
        Set<String> roles = new LinkedHashSet<>();
        for (Object item : items) {
            if (item instanceof String role && !role.isBlank()) {
                roles.add(normalise(role));
            }
        }
        return roles;
    }

    /** {@code strip()}, then upper case with {@code Locale.ROOT}: {@code title} is {@code TITLE} in every default locale. */
    public static String normalise(String role) {
        return role.strip().toUpperCase(Locale.ROOT);
    }
}

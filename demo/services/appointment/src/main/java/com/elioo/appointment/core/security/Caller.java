package com.elioo.appointment.core.security;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * Who is calling (GUIDE §6, decided: D4): the verified subject, its roles and, in a service that
 * serves tenants (P51), the tenant its token names. Controllers receive it as a parameter, use
 * cases take it, and unit tests simply build one: no security needed. Identity always comes from
 * here, never from a path, a header or a body.
 *
 * <p>{@code tenantId} is {@code null} for a caller with no tenant (every caller of a service
 * without tenancy), or a slug. A slug names a schema and a role: nothing else is a tenant id.
 */
public record Caller(String userId, Set<String> roles, String tenantId) {

    /** A tenant id: lower case, starts with a letter, 2 to 31 characters, immutable once issued. */
    public static final Pattern TENANT_SLUG = Pattern.compile("[a-z][a-z0-9-]{1,30}");

    public Caller {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("A caller has a userId");
        }
        if (tenantId != null && !TENANT_SLUG.matcher(tenantId).matches()) {
            throw new IllegalArgumentException("A tenant id is a slug");
        }
        roles = roles == null ? Set.of() : Set.copyOf(roles);
    }

    /** A caller with no tenant: every caller that predates tenancy. */
    public Caller(String userId, Set<String> roles) {
        this(userId, roles, null);
    }

    public boolean hasRole(String role) {
        return roles.contains(role);
    }

    public boolean hasTenant() {
        return tenantId != null;
    }
}

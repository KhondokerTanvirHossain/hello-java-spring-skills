package com.elioo.gateway.auth;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * The tenant claims of an active token, read from the introspection answer only (never from the token's
 * own payload). A claim that is absent or not a string is {@code null}.
 */
public record TokenClaims(String issuer, String clientId, String tenantId, String tenantMode,
        Set<String> organizations) {

    public static final TokenClaims NONE = new TokenClaims(null, null, null, null, Set.of());

    /** {@code iss}; {@code client_id}, else {@code azp}; {@code tenant_id}; {@code tenant_mode}; {@code organization}. */
    public static TokenClaims fromIntrospection(Map<String, Object> answer) {
        String clientId = text(answer.get("client_id"));
        return new TokenClaims(text(answer.get("iss")), clientId != null ? clientId : text(answer.get("azp")),
                text(answer.get("tenant_id")), text(answer.get("tenant_mode")),
                organizations(answer.get("organization")));
    }

    private static String text(Object value) {
        return value instanceof String s ? s : null;
    }

    /**
     * An object (alias to {@code {"id": ...}}) gives the ids; an array gives its strings; anything else, none. Public
     * for {@code RealmTokenCheck}, which reads a token's own {@code organization} claim only to refuse it, never to
     * accept it.
     */
    public static Set<String> organizations(Object value) {
        Set<String> ids = new LinkedHashSet<>();
        if (value instanceof Map<?, ?> map) {
            map.values().forEach(v -> {
                if (v instanceof Map<?, ?> org && org.get("id") instanceof String id) {
                    ids.add(id);
                }
            });
        } else if (value instanceof Iterable<?> items) {
            items.forEach(v -> {
                if (v instanceof String s) {
                    ids.add(s);
                }
            });
        }
        return Set.copyOf(ids);
    }
}

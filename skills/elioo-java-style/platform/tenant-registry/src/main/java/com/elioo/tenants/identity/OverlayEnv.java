package com.elioo.tenants.identity;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.elioo.tenants.config.RegistryProperties.Keycloak;

/**
 * Renders the overlay env file of one run: the system's own values (the file at {@code keycloak.overlay-env}), with
 * what is the run's replaced. A secret is never in it: a key that names a password or a secret is dropped, the admin
 * credentials travel in the process environment, and the registry console's client belongs to the platform realm only.
 */
final class OverlayEnv {

    /** The keys the overlay reads (overlay-lib.sh OVERLAY_KEYS); the child process inherits none of them. */
    static final Set<String> KEYS = Set.of("KC_URL", "KC_REALM", "KC_ADMIN_REALM", "SYSTEM_AUDIENCE", "ROLES", "GATEWAY_CLIENT_ID",
            "GATEWAY_BASE_URL", "MOBILE_CLIENT_ID", "MOBILE_REDIRECT_URIS", "ENVIRONMENT", "TEST_USERNAME", "TEST_ROLE",
            "TEST_USER_ATTRIBUTES", "AUDIT_CONSOLE_CLIENT_ID", "AUDIT_CONSOLE_BASE_URL", "REGISTRY_CONSOLE_CLIENT_ID",
            "REGISTRY_CONSOLE_BASE_URL", "TENANCY", "TENANT_ID", "TENANT_REALM_PREFIX", "GATEWAY_ORIGINS", "API_CLIENT_ROLES",
            "API_CLIENT_AUTH", "API_CLIENT_JWKS_URL");

    private static final Set<String> NOT_FROM_THE_SYSTEM = Set.of("KC_URL", "KC_REALM", "KC_ADMIN_REALM", "TENANCY", "TENANT_ID",
            "TENANT_REALM_PREFIX", "GATEWAY_ORIGINS", "API_CLIENT_ROLES", "API_CLIENT_AUTH", "API_CLIENT_JWKS_URL",
            "REGISTRY_CONSOLE_CLIENT_ID", "REGISTRY_CONSOLE_BASE_URL");

    private OverlayEnv() {
    }

    /**
     * The value of the key in the system's overlay env file, read as overlay-lib.sh's {@code load_overlay_env} reads it:
     * blanks around the key and the value are dropped, and one pair of matching quotes around the value too.
     *
     * @return the value, or null when the file has no such key or its value is empty
     */
    static String value(List<String> lines, String key) {
        for (String raw : lines) {
            String line = raw.strip();
            int eq = line.indexOf('=');
            if (line.isEmpty() || line.startsWith("#") || eq <= 0 || !key.equals(line.substring(0, eq).strip())) {
                continue;
            }
            String value = line.substring(eq + 1).strip();
            if (value.length() >= 2 && (value.charAt(0) == '"' || value.charAt(0) == '\'')
                    && value.charAt(value.length() - 1) == value.charAt(0)) {
                value = value.substring(1, value.length() - 1);
            }
            return value.isEmpty() ? null : value;
        }
        return null;
    }

    /**
     * @param baseLines the lines of the system's overlay env file
     * @return the file's text, one {@code KEY=value} per line
     * @throws IllegalArgumentException a value holds a line break (the message never names the value)
     */
    static String render(List<String> baseLines, Keycloak settings, OverlayRequest request) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String raw : baseLines) {
            String line = raw.strip();
            int eq = line.indexOf('=');
            if (line.isEmpty() || line.startsWith("#") || eq <= 0) {
                continue;
            }
            String key = line.substring(0, eq).strip();
            String upper = key.toUpperCase(Locale.ROOT);
            if (NOT_FROM_THE_SYSTEM.contains(key) || upper.contains("PASSWORD") || upper.contains("SECRET") || upper.equals("KC_ADMIN_USER")) {
                continue;
            }
            values.put(key, line.substring(eq + 1).strip());
        }
        values.put("KC_URL", settings.url());
        values.put("KC_REALM", request.realm());
        values.put("KC_ADMIN_REALM", settings.adminRealm());
        values.put("TENANCY", request.tenancy());
        values.put("TENANT_REALM_PREFIX", settings.realmPrefix());
        if (request.tenantId() != null) {
            values.put("TENANT_ID", request.tenantId());
        }
        if (!request.gatewayOrigins().isEmpty()) {
            values.put("GATEWAY_BASE_URL", request.gatewayOrigins().get(0));
            values.put("GATEWAY_ORIGINS", String.join(",", request.gatewayOrigins()));
        }
        if (request.apiClientSlug() != null) {
            List<String> roles = request.apiClientRoles() != null ? request.apiClientRoles() : settings.apiClientRoles();
            values.put("API_CLIENT_ROLES", String.join(",", roles));
            values.put("API_CLIENT_AUTH", request.apiClientAuth() != null ? request.apiClientAuth() : "client-secret");
            if (request.jwksUrl() != null) {
                values.put("API_CLIENT_JWKS_URL", request.jwksUrl());
            }
        }
        StringBuilder text = new StringBuilder();
        values.forEach((key, value) -> {
            if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
                throw new IllegalArgumentException("an overlay value for " + key + " holds a line break");
            }
            text.append(key).append('=').append(value).append('\n');
        });
        return text.toString();
    }
}

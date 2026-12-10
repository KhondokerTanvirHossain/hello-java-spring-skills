package com.elioo.gateway.route;

import java.util.Set;

import com.elioo.gateway.auth.keycloak.KnownRealms;

/**
 * What the auth host lets through to Keycloak: the sign-in, token, logout, key and user-info endpoints
 * of the one configured realm, its discovery document, its login pages and brokering, and the static
 * resources. Everything else (the admin console, other realms, introspection, client registration)
 * is 404 without a call. Judged on the raw path: any encoded or dot-segment trick is refused.
 */
public final class AuthHostAllowlist {

    private static final String REALMS = "/realms/";
    private static final String OIDC = "protocol/openid-connect/";
    private static final Set<String> OIDC_ENDPOINTS = Set.of("auth", "token", "logout", "certs", "userinfo");

    private AuthHostAllowlist() {
    }

    public static boolean allowed(String rawPath, String realm) {
        return realm != null && allowed(rawPath, KnownRealms.only(realm));
    }

    /** As above, for every realm {@code realms} knows. */
    public static boolean allowed(String rawPath, KnownRealms realms) {
        if (rawPath == null || realms == null || !rawPath.startsWith("/") || ApiPath.containsForbidden(rawPath)
                || hasDotSegment(rawPath)) {
            return false;
        }
        if (rawPath.startsWith(REALMS)) {
            int slash = rawPath.indexOf('/', REALMS.length());
            if (slash < 0 || !realms.contains(rawPath.substring(REALMS.length(), slash))) {
                return false;
            }
            String rest = rawPath.substring(slash + 1);
            if (rest.startsWith(OIDC)) {
                return OIDC_ENDPOINTS.contains(rest.substring(OIDC.length()));
            }
            return rest.equals(".well-known/openid-configuration")
                    || hasRemainder(rest, "login-actions/")
                    || hasRemainder(rest, "broker/");
        }
        return hasRemainder(rawPath, "/resources/");
    }

    private static boolean hasRemainder(String path, String prefix) {
        return path.startsWith(prefix) && path.length() > prefix.length();
    }

    private static boolean hasDotSegment(String path) {
        for (String segment : path.split("/")) {
            if (segment.equals(".") || segment.equals("..")) {
                return true;
            }
        }
        return false;
    }
}

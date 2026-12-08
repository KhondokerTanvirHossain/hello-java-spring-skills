package com.elioo.gateway.auth.keycloak;

import java.net.URI;

/**
 * Where Keycloak is, seen from two sides: the public issuer (the browser's address, which is the auth
 * host) and the internal URL (the gateway's own address for it, used for every call it makes).
 */
public record KeycloakEndpoints(URI publicIssuer, URI internalUrl, String realm, String authHost) {

    private static final String REALMS = "/realms/";
    private static final String OIDC = "/protocol/openid-connect";

    public static KeycloakEndpoints of(URI publicIssuer, URI internalUrl) {
        String path = publicIssuer.getPath();
        int at = path == null ? -1 : path.indexOf(REALMS);
        if (at < 0 || publicIssuer.getHost() == null) {
            throw new IllegalArgumentException("The public issuer must look like https://host/realms/<realm>");
        }
        String rest = path.substring(at + REALMS.length());
        int slash = rest.indexOf('/');
        String realm = slash < 0 ? rest : rest.substring(0, slash);
        if (realm.isEmpty()) {
            throw new IllegalArgumentException("The public issuer names no realm");
        }
        String authHost = publicIssuer.getPort() == -1
                ? publicIssuer.getHost() : publicIssuer.getHost() + ":" + publicIssuer.getPort();
        return new KeycloakEndpoints(publicIssuer, internalUrl, realm, authHost);
    }

    /**
     * The same Keycloak, another realm: same hosts and internal URL, the issuer's {@code /realms/<x>}
     * replaced by {@code /realms/<realm>}.
     */
    public KeycloakEndpoints forRealm(String realm) {
        String text = publicIssuer.toString();
        int at = text.indexOf(REALMS);
        return of(URI.create(text.substring(0, at + REALMS.length()) + realm), internalUrl);
    }

    /** The browser's sign-in page. */
    public URI authorization() {
        return URI.create(trim(publicIssuer) + OIDC + "/auth");
    }

    /** RP-initiated logout, in the browser. */
    public URI endSession() {
        return URI.create(trim(publicIssuer) + OIDC + "/logout");
    }

    public URI token() {
        return internal(OIDC + "/token");
    }

    public URI introspection() {
        return internal(OIDC + "/token/introspect");
    }

    public URI jwks() {
        return internal(OIDC + "/certs");
    }

    public URI userInfo() {
        return internal(OIDC + "/userinfo");
    }

    private URI internal(String suffix) {
        return URI.create(trim(internalUrl) + REALMS + realm + suffix);
    }

    private static String trim(URI uri) {
        String text = uri.toString();
        return text.endsWith("/") ? text.substring(0, text.length() - 1) : text;
    }
}

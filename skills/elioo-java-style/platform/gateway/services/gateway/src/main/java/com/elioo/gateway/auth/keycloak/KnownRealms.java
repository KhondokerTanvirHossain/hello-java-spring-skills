package com.elioo.gateway.auth.keycloak;

/** Which realms of the configured Keycloak the gateway serves and trusts. */
@FunctionalInterface
public interface KnownRealms {

    boolean contains(String realm);

    /** Exactly one realm: today's gateway. */
    static KnownRealms only(String realm) {
        return realm::equals;
    }
}

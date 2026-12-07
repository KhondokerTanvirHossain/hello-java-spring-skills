package com.elioo.gateway.edge;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.Optional;

import org.springframework.http.server.reactive.ServerHttpRequest;

import com.elioo.gateway.auth.keycloak.KeycloakEndpoints;

/** Which of the two hosts a request came to: the app host, or the auth host (Keycloak systems only). */
public final class Hosts {

    private Hosts() {
    }

    /**
     * True when the Host header names the issuer's host, compared without regard to case; the port is
     * compared only when the issuer names one. Always false when the provider is not Keycloak.
     */
    public static boolean isAuthHost(ServerHttpRequest request, Optional<KeycloakEndpoints> keycloak) {
        if (keycloak.isEmpty()) {
            return false;
        }
        InetSocketAddress host = request.getHeaders().getHost();
        if (host == null) {
            return false;
        }
        URI issuer = keycloak.get().publicIssuer();
        if (!issuer.getHost().equalsIgnoreCase(host.getHostString())) {
            return false;
        }
        return issuer.getPort() == -1 || issuer.getPort() == host.getPort();
    }
}

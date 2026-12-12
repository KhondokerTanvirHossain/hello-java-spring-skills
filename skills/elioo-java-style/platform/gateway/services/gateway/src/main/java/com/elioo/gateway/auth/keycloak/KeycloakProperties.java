package com.elioo.gateway.auth.keycloak;

import java.net.URI;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Keycloak systems only (bound only when the provider is keycloak, so a Firebase system needs none of these).
 * publicIssuer: the browser's address; internalUrl: the gateway's own; publicBaseUrl: the gateway's public address.
 */
@ConfigurationProperties("elioo.gateway.auth.keycloak")
public record KeycloakProperties(URI publicIssuer, URI internalUrl, String clientId, String clientSecret,
        URI publicBaseUrl) {

    /** Never the client secret: shown as {@code ***} when set, {@code none} when blank (D17, P32). */
    @Override
    public String toString() {
        return "KeycloakProperties[publicIssuer=" + publicIssuer + ", internalUrl=" + internalUrl + ", clientId="
                + clientId + ", clientSecret=" + (clientSecret == null || clientSecret.isBlank() ? "none" : "***")
                + ", publicBaseUrl=" + publicBaseUrl + "]";
    }
}

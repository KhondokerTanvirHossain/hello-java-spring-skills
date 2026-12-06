package com.elioo.gateway.auth.keycloak;

import java.net.URI;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Keycloak systems: where Keycloak is (KEYCLOAK_PUBLIC_ISSUER for the browser, KEYCLOAK_INTERNAL_URL for the gateway). */
@Configuration
@ConditionalOnProperty(name = "elioo.gateway.auth.provider", havingValue = "keycloak", matchIfMissing = true)
public class KeycloakAuthConfig {

    @Bean
    public KeycloakEndpoints keycloakEndpoints(
            @Value("${elioo.gateway.auth.keycloak.public-issuer}") URI publicIssuer,
            @Value("${elioo.gateway.auth.keycloak.internal-url}") URI internalUrl) {
        return KeycloakEndpoints.of(publicIssuer, internalUrl);
    }
}

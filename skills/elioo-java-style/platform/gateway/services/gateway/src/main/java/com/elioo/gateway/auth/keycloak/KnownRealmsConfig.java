package com.elioo.gateway.auth.keycloak;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Without tenancy the gateway knows one realm, the configured one (none at all under another provider). */
@Configuration
@ConditionalOnProperty(name = "elioo.tenancy.enabled", havingValue = "false", matchIfMissing = true)
public class KnownRealmsConfig {

    @Bean
    public KnownRealms knownRealms(ObjectProvider<KeycloakEndpoints> keycloak) {
        KeycloakEndpoints k = keycloak.getIfAvailable();
        return k == null ? realm -> false : KnownRealms.only(k.realm());
    }
}

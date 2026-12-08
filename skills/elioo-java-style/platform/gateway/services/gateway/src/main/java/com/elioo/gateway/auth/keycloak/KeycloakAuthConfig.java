package com.elioo.gateway.auth.keycloak;

import java.time.Duration;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.web.reactive.function.client.WebClient;

import com.elioo.gateway.auth.AuthProperties;
import com.elioo.gateway.auth.TokenCheck;

import io.netty.channel.ChannelOption;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

/**
 * Keycloak systems: where Keycloak is (KEYCLOAK_PUBLIC_ISSUER for the browser, KEYCLOAK_INTERNAL_URL for
 * the gateway), and the token check against it: a local signature and expiry look, then RFC 7662
 * introspection on a pool of its own, {@code elioo-auth-server}.
 */
@Configuration
@EnableConfigurationProperties(KeycloakProperties.class)
@ConditionalOnProperty(name = "elioo.gateway.auth.provider", havingValue = "keycloak", matchIfMissing = true)
public class KeycloakAuthConfig {

    @Bean
    public KeycloakEndpoints keycloakEndpoints(KeycloakProperties k) {
        return KeycloakEndpoints.of(k.publicIssuer(), k.internalUrl());
    }

    @Bean
    public WebClient introspectionClient(AuthProperties properties) {
        return introspectionClient(properties.introspection());
    }

    /** Connect and response timeouts and the pool come from the introspection budget. */
    public static WebClient introspectionClient(AuthProperties.Introspection budget) {
        return WebClient.builder().clientConnector(connector("elioo-auth-server", budget)).build();
    }

    /** A connector on a pool of its own, {@code poolName}, with the budget's timeouts and limits. */
    public static ReactorClientHttpConnector connector(String poolName, AuthProperties.Budget budget) {
        ConnectionProvider pool = ConnectionProvider.builder(poolName)
                .maxConnections(budget.maxConnections())
                .pendingAcquireTimeout(budget.pendingAcquireTimeout())
                .pendingAcquireMaxCount(budget.pendingAcquireMaxCount())
                .maxIdleTime(Duration.ofSeconds(30))
                .build();
        HttpClient http = HttpClient.create(pool)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) budget.connectTimeout().toMillis())
                .responseTimeout(budget.responseTimeout());
        return new ReactorClientHttpConnector(http);
    }

    @Bean
    public LocalJwtPreCheck localJwtPreCheck(KeycloakEndpoints endpoints, WebClient introspectionClient) {
        return preCheck(endpoints, introspectionClient);
    }

    public static LocalJwtPreCheck preCheck(KeycloakEndpoints endpoints, WebClient client) {
        NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder.withJwkSetUri(endpoints.jwks().toString())
                .webClient(client).build();
        // Signature and expiry only: the issuer and audience are the auth server's to judge.
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(new JwtTimestampValidator()));
        return new LocalJwtPreCheck(decoder);
    }

    /** The provider's own check; {@code TokenCheckConfig} wraps it in the breaker every caller gets. */
    @Bean
    @ConditionalOnProperty(name = "elioo.tenancy.enabled", havingValue = "false", matchIfMissing = true)
    public TokenCheck providerTokenCheck(WebClient introspectionClient, KeycloakEndpoints endpoints,
            KeycloakProperties k, LocalJwtPreCheck preCheck) {
        return new Rfc7662TokenCheck(introspectionClient, endpoints, k.clientId(), k.clientSecret(), preCheck);
    }
}

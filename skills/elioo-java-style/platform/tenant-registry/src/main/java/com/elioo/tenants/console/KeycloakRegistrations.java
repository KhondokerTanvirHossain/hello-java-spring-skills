package com.elioo.tenants.console;

import java.util.Map;
import java.util.function.Function;

import org.springframework.core.env.Environment;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.ClientRegistrations;
import org.springframework.security.oauth2.core.AuthorizationGrantType;

import lombok.extern.slf4j.Slf4j;

/**
 * The one client registration, {@code keycloak} (the confidential client {@code REGISTRY_CONSOLE_CLIENT_ID} of the platform
 * realm), read from {@code spring.security.oauth2.client.*} on first use, not at start: the registry runs its API and its
 * engine whether or not the identity provider answers, and a console whose issuer is down fails its sign-in, not the
 * service's start. The endpoints come from the issuer's discovery document ({@code REGISTRY_OIDC_ISSUER_URI}) or, where the
 * issuer is not reachable from inside the container, from the explicit {@code authorization-uri}, {@code token-uri} and
 * {@code jwk-set-uri} properties, with the {@code issuer-uri} still set: it is the issuer the ID token names, and every
 * token's {@code iss} is checked against it. A failed discovery is not remembered: the next sign-in asks again.
 */
@Slf4j
public final class KeycloakRegistrations implements ClientRegistrationRepository {

    public static final String REGISTRATION_ID = "keycloak";

    private static final String REGISTRATION = "spring.security.oauth2.client.registration.keycloak.";
    private static final String PROVIDER = "spring.security.oauth2.client.provider.keycloak.";

    private final Environment environment;
    private final Function<String, ClientRegistration.Builder> discovery;
    private volatile ClientRegistration registration;

    public KeycloakRegistrations(Environment environment) {
        this(environment, ClientRegistrations::fromIssuerLocation);
    }

    /** @param discovery the registration an issuer's discovery document gives; the unit test's stand-in for the network */
    KeycloakRegistrations(Environment environment, Function<String, ClientRegistration.Builder> discovery) {
        this.environment = environment;
        this.discovery = discovery;
    }

    @Override
    public ClientRegistration findByRegistrationId(String registrationId) {
        if (!REGISTRATION_ID.equals(registrationId)) {
            return null;
        }
        ClientRegistration resolved = registration;
        if (resolved == null) {
            synchronized (this) {
                resolved = registration;
                if (resolved == null) {
                    resolved = build();
                    registration = resolved;
                }
            }
        }
        return resolved;
    }

    /** The registration, or the reason there is none; package-private for the unit test. */
    ClientRegistration build() {
        String issuer = property(PROVIDER + "issuer-uri");
        String authorizationUri = property(PROVIDER + "authorization-uri");
        ClientRegistration.Builder builder;
        if (!authorizationUri.isEmpty()) {
            builder = ClientRegistration.withRegistrationId(REGISTRATION_ID)
                    .authorizationUri(authorizationUri)
                    .tokenUri(required(PROVIDER + "token-uri"))
                    .jwkSetUri(required(PROVIDER + "jwk-set-uri"))
                    // The issuer as the ID token names it (the browser-facing address): without it the token's
                    // iss is never checked, and a token of another realm signed with these keys would pass.
                    .issuerUri(required(PROVIDER + "issuer-uri"))
                    .providerConfigurationMetadata(Map.of("issuer", required(PROVIDER + "issuer-uri")))
                    .userNameAttributeName("sub");
        } else if (!issuer.isEmpty()) {
            try {
                builder = discovery.apply(issuer).registrationId(REGISTRATION_ID);
            } catch (RuntimeException e) {
                log.warn("The identity provider's discovery document could not be read, {}", e.getClass().getSimpleName());
                throw e;
            }
        } else {
            throw new IllegalStateException("The console needs REGISTRY_OIDC_ISSUER_URI, or " + PROVIDER
                    + "authorization-uri, token-uri and jwk-set-uri");
        }
        return builder.clientId(required(REGISTRATION + "client-id"))
                .clientSecret(property(REGISTRATION + "client-secret"))
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
                .scope("openid")
                .build();
    }

    private String property(String name) {
        String value = environment.getProperty(name);
        return value == null ? "" : value.strip();
    }

    private String required(String name) {
        String value = property(name);
        if (value.isEmpty()) {
            throw new IllegalStateException("The console needs " + name);
        }
        return value;
    }
}

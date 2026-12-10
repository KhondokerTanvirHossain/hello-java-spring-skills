package com.elioo.audit.console;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.springframework.core.env.Environment;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.ClientRegistrations;
import org.springframework.security.oauth2.core.AuthorizationGrantType;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import lombok.extern.slf4j.Slf4j;

/**
 * The one client registration, {@code keycloak} (confidential client {@code <system>-audit}), read from
 * {@code spring.security.oauth2.client.*} on first use, not at start: the service ingests the audit trail
 * whether or not the identity provider answers, and a console whose issuer is down fails its sign-in, not
 * the service's start. The endpoints come from the issuer's discovery document
 * ({@code AUDIT_OIDC_ISSUER_URI}) or, where the issuer is not reachable from inside the container, from the
 * explicit {@code authorization-uri}, {@code token-uri} and {@code jwk-set-uri} properties, with the
 * {@code issuer-uri} still set: it is the issuer the ID token names, and every token's {@code iss} is checked
 * against it. A failed
 * discovery is not remembered: the next sign-in asks again.
 *
 * <p>The {@code keycloak} registration asks for the scope {@code openid}. With {@code elioo.audit.tenancy.enabled} and
 * {@code elioo.audit.tenancy.organization-scope} (on in application.properties) it asks for {@code openid organization}:
 * the platform realm is the shared realm, where an organization-mode auditor's ID token carries the organization's
 * {@code tenant_id} only when the scope {@code organization} is asked for (the overlay makes it an optional scope of the
 * audit console's client). With tenancy off it is {@code openid}, exactly as before.
 *
 * <p>With {@code elioo.audit.tenancy.enabled}, also {@code tenant-<slug>} (R8) for a valid slug: the
 * {@code keycloak} registration's client id and secret, with the scope {@code openid} (a tenant realm has no
 * organizations, and Keycloak refuses a scope the client does not have), against the issuer {@code issuer-base-uri + realm-prefix
 * + slug}, whose endpoints are discovered there on first use. No slug is looked up before it is a slug, and at most
 * {@value #TENANT_REGISTRATIONS} are kept (the least recently used leaves first), so a client cannot make the service
 * hold one per string it can send.
 */
@Slf4j
final class KeycloakRegistrations implements ClientRegistrationRepository {

    static final String REGISTRATION_ID = "keycloak";
    static final String TENANT_PREFIX = "tenant-";
    static final int TENANT_REGISTRATIONS = 1000;
    private static final Pattern SLUG = Pattern.compile("^[a-z][a-z0-9-]{1,30}$");
    private static final String TENANCY = "elioo.audit.tenancy.";
    private static final List<String> OPENID = List.of("openid");

    private static final String REGISTRATION = "spring.security.oauth2.client.registration.keycloak.";
    private static final String PROVIDER = "spring.security.oauth2.client.provider.keycloak.";

    private final Environment environment;
    private final Function<String, ClientRegistration.Builder> discovery;
    private final Cache<String, ClientRegistration> tenants = Caffeine.newBuilder()
            .maximumSize(TENANT_REGISTRATIONS).build();
    private volatile ClientRegistration registration;

    KeycloakRegistrations(Environment environment) {
        this(environment, ClientRegistrations::fromIssuerLocation);
    }

    /** @param discovery the registration an issuer's discovery document gives; the unit test's stand-in for the network */
    KeycloakRegistrations(Environment environment, Function<String, ClientRegistration.Builder> discovery) {
        this.environment = environment;
        this.discovery = discovery;
    }

    @Override
    public ClientRegistration findByRegistrationId(String registrationId) {
        if (registrationId != null && registrationId.startsWith(TENANT_PREFIX)) {
            return tenant(registrationId.substring(TENANT_PREFIX.length()));
        }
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

    /** The tenant's registration, or null: tenancy off, or no slug. A failed discovery throws and keeps nothing. */
    private ClientRegistration tenant(String slug) {
        if (!"true".equalsIgnoreCase(property(TENANCY + "enabled")) || !SLUG.matcher(slug).matches()) {
            return null;
        }
        return tenants.get(slug, key -> {
            String prefix = environment.getProperty(TENANCY + "realm-prefix", "t-");
            String issuer = required(TENANCY + "issuer-base-uri") + prefix + key;
            ClientRegistration.Builder builder;
            try {
                builder = discovery.apply(issuer);
            } catch (RuntimeException e) {
                log.warn("A tenant realm's discovery document could not be read, {}", e.getClass().getSimpleName());
                throw e;
            }
            return withClient(builder.registrationId(TENANT_PREFIX + key), OPENID).build();
        });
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
                builder = ClientRegistrations.fromIssuerLocation(issuer).registrationId(REGISTRATION_ID);
            } catch (RuntimeException e) {
                log.warn("The identity provider's discovery document could not be read, {}", e.getClass().getSimpleName());
                throw e;
            }
        } else {
            throw new IllegalStateException("The console needs AUDIT_OIDC_ISSUER_URI, or " + PROVIDER
                    + "authorization-uri, token-uri and jwk-set-uri");
        }
        return withClient(builder, platformScopes()).build();
    }

    /** The platform registration's scopes: {@code openid}, and {@code organization} with tenancy on (see the class). */
    List<String> platformScopes() {
        boolean organizations = "true".equalsIgnoreCase(property(TENANCY + "enabled"))
                && "true".equalsIgnoreCase(property(TENANCY + "organization-scope"));
        return organizations ? List.of("openid", "organization") : OPENID;
    }

    /** The one confidential client, whichever realm's issuer it is registered against. */
    private ClientRegistration.Builder withClient(ClientRegistration.Builder builder, List<String> scopes) {
        return builder.clientId(required(REGISTRATION + "client-id"))
                .clientSecret(property(REGISTRATION + "client-secret"))
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
                .scope(scopes);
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

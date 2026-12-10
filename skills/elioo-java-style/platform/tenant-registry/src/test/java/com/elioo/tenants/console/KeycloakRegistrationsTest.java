package com.elioo.tenants.console;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.oauth2.client.registration.ClientRegistration;

@DisplayName("KeycloakRegistrations")
class KeycloakRegistrationsTest {

    private static final String PROVIDER = "spring.security.oauth2.client.provider.keycloak.";
    private static final String REGISTRATION = "spring.security.oauth2.client.registration.keycloak.";

    private static ClientRegistration.Builder discovered(String issuer) {
        return ClientRegistration.withRegistrationId("x").authorizationUri(issuer + "/auth").tokenUri(issuer + "/token")
                .jwkSetUri(issuer + "/certs").issuerUri(issuer).userNameAttributeName("sub");
    }

    @Test
    @DisplayName("nothing is read at construction, and one registration is built on first use and kept")
    void lazyAndKept() {
        AtomicInteger lookups = new AtomicInteger();
        MockEnvironment environment = new MockEnvironment().withProperty(PROVIDER + "issuer-uri", "https://idp/realms/platform")
                .withProperty(REGISTRATION + "client-id", "tenant-registry").withProperty(REGISTRATION + "client-secret", "s");
        KeycloakRegistrations registrations = new KeycloakRegistrations(environment, issuer -> {
            lookups.incrementAndGet();
            return discovered(issuer);
        });
        assertThat(lookups).hasValue(0);

        ClientRegistration first = registrations.findByRegistrationId("keycloak");

        assertThat(first.getClientId()).isEqualTo("tenant-registry");
        assertThat(first.getRedirectUri()).isEqualTo("{baseUrl}/login/oauth2/code/{registrationId}");
        assertThat(registrations.findByRegistrationId("keycloak")).isSameAs(first);
        assertThat(lookups).hasValue(1);
        assertThat(registrations.findByRegistrationId("tenant-acme")).isNull();
    }

    @Test
    @DisplayName("explicit endpoints need the issuer too, and no issuer at all is refused at first use")
    void explicitEndpointsAndMissingIssuer() {
        MockEnvironment explicit = new MockEnvironment().withProperty(REGISTRATION + "client-id", "c")
                .withProperty(PROVIDER + "authorization-uri", "https://browser/auth").withProperty(PROVIDER + "token-uri", "http://kc/token")
                .withProperty(PROVIDER + "jwk-set-uri", "http://kc/certs");
        assertThatThrownBy(() -> new KeycloakRegistrations(explicit).build()).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("issuer-uri");
        explicit.setProperty(PROVIDER + "issuer-uri", "https://browser/realms/platform");
        assertThat(new KeycloakRegistrations(explicit).build().getProviderDetails().getIssuerUri()).isEqualTo("https://browser/realms/platform");

        assertThatThrownBy(() -> new KeycloakRegistrations(new MockEnvironment()).findByRegistrationId("keycloak"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("REGISTRY_OIDC_ISSUER_URI");
    }
}

package com.elioo.audit.console;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.oauth2.client.oidc.authentication.OidcIdTokenValidator;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.jwt.Jwt;

@DisplayName("KeycloakRegistrations")
class KeycloakRegistrationsTest {

    private static final String ISSUER = "https://idp.example.org/realms/main";
    private static final String PROVIDER = "spring.security.oauth2.client.provider.keycloak.";

    private static MockEnvironment explicit() {
        return new MockEnvironment()
                .withProperty("spring.security.oauth2.client.registration.keycloak.client-id", "system-audit")
                .withProperty("spring.security.oauth2.client.registration.keycloak.client-secret", "secret")
                .withProperty(PROVIDER + "authorization-uri", ISSUER + "/auth")
                .withProperty(PROVIDER + "token-uri", "http://keycloak:8080/realms/main/token")
                .withProperty(PROVIDER + "jwk-set-uri", "http://keycloak:8080/realms/main/certs");
    }

    private static Jwt idToken(String issuer) {
        return Jwt.withTokenValue("token").header("alg", "RS256").issuer(issuer).subject("user-1")
                .audience(List.of("system-audit")).issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(300))
                .build();
    }

    @Test
    @DisplayName("with explicit endpoints the issuer is still checked: an ID token of another issuer is rejected")
    void wrongIssuerRejected() {
        ClientRegistration registration = new KeycloakRegistrations(explicit().withProperty(PROVIDER + "issuer-uri", ISSUER))
                .findByRegistrationId("keycloak");
        OidcIdTokenValidator validator = new OidcIdTokenValidator(registration);

        assertThat(validator.validate(idToken(ISSUER)).hasErrors()).isFalse();
        assertThat(validator.validate(idToken("https://other.example.org/realms/main")).hasErrors()).isTrue();
    }

    @Test
    @DisplayName("explicit endpoints with no issuer are refused: the token's issuer could not be checked")
    void explicitEndpointsNeedTheIssuer() {
        KeycloakRegistrations registrations = new KeycloakRegistrations(explicit());

        assertThatThrownBy(() -> registrations.findByRegistrationId("keycloak"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("issuer-uri");
    }

    @Test
    @DisplayName("another registration id is none")
    void unknownRegistration() {
        assertThat(new KeycloakRegistrations(explicit()).findByRegistrationId("other")).isNull();
    }
}

package com.elioo.audit.console;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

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

    private static final String TENANCY = "elioo.audit.tenancy.";

    private static MockEnvironment tenancyOn() {
        return explicit().withProperty(PROVIDER + "issuer-uri", ISSUER)
                .withProperty(TENANCY + "enabled", "true")
                .withProperty(TENANCY + "issuer-base-uri", "https://idp.example.org/realms/")
                .withProperty(TENANCY + "realm-prefix", "t-");
    }

    /** What discovery would answer for a tenant issuer, without a network: the endpoints under the issuer. */
    private static Function<String, ClientRegistration.Builder> discovery(List<String> asked) {
        return issuer -> {
            asked.add(issuer);
            return ClientRegistration.withRegistrationId("discovered")
                    .authorizationUri(issuer + "/auth").tokenUri(issuer + "/token").jwkSetUri(issuer + "/certs")
                    .issuerUri(issuer).userNameAttributeName("sub");
        };
    }

    @Test
    @DisplayName("tenant-<slug> is the keycloak registration's client, secret and scopes against the tenant realm's issuer")
    void tenantRegistrationUsesTheTenantIssuer() {
        List<String> asked = new ArrayList<>();
        KeycloakRegistrations registrations = new KeycloakRegistrations(tenancyOn(), discovery(asked));

        ClientRegistration tenant = registrations.findByRegistrationId("tenant-acme");
        ClientRegistration main = registrations.findByRegistrationId("keycloak");

        assertThat(asked).containsExactly("https://idp.example.org/realms/t-acme");
        assertThat(tenant.getRegistrationId()).isEqualTo("tenant-acme");
        assertThat(tenant.getClientId()).isEqualTo(main.getClientId()).isEqualTo("system-audit");
        assertThat(tenant.getClientSecret()).isEqualTo(main.getClientSecret()).isEqualTo("secret");
        assertThat(tenant.getScopes()).isEqualTo(main.getScopes());
        assertThat(tenant.getProviderDetails().getIssuerUri()).isEqualTo("https://idp.example.org/realms/t-acme");
        assertThat(tenant.getRedirectUri()).isEqualTo("{baseUrl}/login/oauth2/code/{registrationId}");
        assertThat(registrations.findByRegistrationId("tenant-acme")).isSameAs(tenant);
        assertThat(asked).hasSize(1);
    }

    @Test
    @DisplayName("the platform registration asks for openid organization with tenancy on, and exactly openid with it off")
    void platformScopesFollowTenancy() {
        MockEnvironment off = explicit().withProperty(PROVIDER + "issuer-uri", ISSUER)
                .withProperty(TENANCY + "organization-scope", "true");
        assertThat(new KeycloakRegistrations(off).findByRegistrationId("keycloak").getScopes()).containsExactly("openid");

        List<String> asked = new ArrayList<>();
        KeycloakRegistrations on = new KeycloakRegistrations(tenancyOn().withProperty(TENANCY + "organization-scope", "true"),
                discovery(asked));
        assertThat(on.findByRegistrationId("keycloak").getScopes()).containsExactly("openid", "organization");
        // A tenant realm has no organizations: its registration asks for openid alone.
        assertThat(on.findByRegistrationId("tenant-acme").getScopes()).containsExactly("openid");

        KeycloakRegistrations without = new KeycloakRegistrations(tenancyOn().withProperty(TENANCY + "organization-scope", "false"));
        assertThat(without.findByRegistrationId("keycloak").getScopes()).containsExactly("openid");
    }

    @Test
    @DisplayName("a registration id whose slug is not a slug has none, and discovery is never asked")
    void badSlugHasNoRegistration() {
        List<String> asked = new ArrayList<>();
        KeycloakRegistrations registrations = new KeycloakRegistrations(tenancyOn(), discovery(asked));

        for (String id : List.of("tenant-", "tenant-A", "tenant-1acme", "tenant-a", "tenant-acme/../x",
                "tenant-acme corp", "tenant-" + "a".repeat(40), "tenants-acme")) {
            assertThat(registrations.findByRegistrationId(id)).as(id).isNull();
        }
        assertThat(asked).isEmpty();
    }

    @Test
    @DisplayName("with tenancy off there is no tenant registration")
    void tenancyOffHasNoTenantRegistration() {
        List<String> asked = new ArrayList<>();
        MockEnvironment off = explicit().withProperty(PROVIDER + "issuer-uri", ISSUER)
                .withProperty(TENANCY + "issuer-base-uri", "https://idp.example.org/realms/");

        assertThat(new KeycloakRegistrations(off, discovery(asked)).findByRegistrationId("tenant-acme")).isNull();
        assertThat(asked).isEmpty();
    }

    @Test
    @DisplayName("a tenant registration is not kept when discovery fails: the next sign-in asks again")
    void failedDiscoveryIsNotRemembered() {
        List<String> asked = new ArrayList<>();
        boolean[] down = {true};
        Function<String, ClientRegistration.Builder> flaky = issuer -> {
            if (down[0]) {
                throw new IllegalStateException("down");
            }
            return discovery(asked).apply(issuer);
        };
        KeycloakRegistrations registrations = new KeycloakRegistrations(tenancyOn(), flaky);

        assertThatThrownBy(() -> registrations.findByRegistrationId("tenant-acme")).isInstanceOf(IllegalStateException.class);
        down[0] = false;
        assertThat(registrations.findByRegistrationId("tenant-acme")).isNotNull();
    }
}

package com.elioo.gateway.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

class TokenClaimsTest {

    @Test
    void readsTenantClaims() {
        TokenClaims claims = TokenClaims.fromIntrospection(Map.of("iss", "https://auth.example/realms/t-acme",
                "client_id", "gw", "tenant_id", "acme", "tenant_mode", "realm"));

        assertThat(claims).isEqualTo(new TokenClaims("https://auth.example/realms/t-acme", "gw", "acme", "realm",
                Set.of()));
    }

    @Test
    void clientIdFallsBackToAzp() {
        assertThat(TokenClaims.fromIntrospection(Map.of("azp", "web")).clientId()).isEqualTo("web");
        assertThat(TokenClaims.fromIntrospection(Map.of("client_id", "gw", "azp", "web")).clientId()).isEqualTo("gw");
    }

    @Test
    void organizationObjectGivesIds() {
        TokenClaims claims = TokenClaims.fromIntrospection(Map.of("organization",
                Map.of("beta", Map.of("id", "0f1e"), "gamma", Map.of("name", "no id"))));

        assertThat(claims.organizations()).containsExactly("0f1e");
    }

    @Test
    void organizationArrayGivesStrings() {
        TokenClaims claims = TokenClaims.fromIntrospection(Map.of("organization", List.of("a1", 7, "b2")));

        assertThat(claims.organizations()).containsExactlyInAnyOrder("a1", "b2");
    }

    @Test
    void organizationOtherShapeIsEmpty() {
        assertThat(TokenClaims.fromIntrospection(Map.of("organization", "acme")).organizations()).isEmpty();
        assertThat(TokenClaims.fromIntrospection(Map.of()).organizations()).isEmpty();
    }

    @Test
    void nonStringTenantIdIsNull() {
        TokenClaims claims = TokenClaims.fromIntrospection(Map.of("tenant_id", 5, "tenant_mode", List.of("realm"),
                "iss", true, "client_id", 1));

        assertThat(claims).isEqualTo(TokenClaims.NONE);
    }
}

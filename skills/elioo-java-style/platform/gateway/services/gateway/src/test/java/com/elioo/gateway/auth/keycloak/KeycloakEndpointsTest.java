package com.elioo.gateway.auth.keycloak;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;

import org.junit.jupiter.api.Test;

class KeycloakEndpointsTest {

    @Test
    void derivesEveryAddress() {
        KeycloakEndpoints k = KeycloakEndpoints.of(URI.create("https://auth.example/realms/health"),
                URI.create("http://keycloak:8080"));

        assertThat(k.realm()).isEqualTo("health");
        assertThat(k.authHost()).isEqualTo("auth.example");
        assertThat(k.authorization()).hasToString("https://auth.example/realms/health/protocol/openid-connect/auth");
        assertThat(k.endSession()).hasToString("https://auth.example/realms/health/protocol/openid-connect/logout");
        assertThat(k.token()).hasToString("http://keycloak:8080/realms/health/protocol/openid-connect/token");
        assertThat(k.introspection())
                .hasToString("http://keycloak:8080/realms/health/protocol/openid-connect/token/introspect");
        assertThat(k.jwks()).hasToString("http://keycloak:8080/realms/health/protocol/openid-connect/certs");
        assertThat(k.userInfo()).hasToString("http://keycloak:8080/realms/health/protocol/openid-connect/userinfo");
    }

    @Test
    void forRealmKeepsHostsAndChangesRealm() {
        KeycloakEndpoints k = KeycloakEndpoints.of(URI.create("https://auth.example/realms/demo"),
                URI.create("http://keycloak:8080"));

        KeycloakEndpoints tenant = k.forRealm("t-acme");

        assertThat(tenant.realm()).isEqualTo("t-acme");
        assertThat(tenant.authHost()).isEqualTo("auth.example");
        assertThat(tenant.publicIssuer()).hasToString("https://auth.example/realms/t-acme");
        assertThat(tenant.introspection())
                .hasToString("http://keycloak:8080/realms/t-acme/protocol/openid-connect/token/introspect");
    }

    @Test
    void keepsAPortAndIgnoresTrailingSlashes() {
        KeycloakEndpoints k = KeycloakEndpoints.of(URI.create("http://localhost:8180/realms/demo/"),
                URI.create("http://keycloak:8080/"));

        assertThat(k.authHost()).isEqualTo("localhost:8180");
        assertThat(k.token()).hasToString("http://keycloak:8080/realms/demo/protocol/openid-connect/token");
        assertThat(k.authorization()).hasToString("http://localhost:8180/realms/demo/protocol/openid-connect/auth");
    }

    @Test
    void refusesAnIssuerWithoutARealm() {
        assertThatThrownBy(() -> KeycloakEndpoints.of(URI.create("https://auth.example/"), URI.create("http://k:8080")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

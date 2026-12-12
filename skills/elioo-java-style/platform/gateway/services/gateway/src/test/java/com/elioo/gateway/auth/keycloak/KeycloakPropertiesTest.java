package com.elioo.gateway.auth.keycloak;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;

import org.junit.jupiter.api.Test;

class KeycloakPropertiesTest {

    @Test
    void toStringHidesTheSecret() {
        KeycloakProperties properties = new KeycloakProperties(URI.create("https://id.example.test/realms/main"),
                URI.create("http://keycloak:8080/realms/main"), "gateway", "s3cr3t-value",
                URI.create("https://gateway.example.test"));

        assertThat(properties.toString()).doesNotContain("s3cr3t-value").contains("clientSecret=***")
                .contains("clientId=gateway");
    }

    @Test
    void toStringShowsNoneForABlankSecret() {
        KeycloakProperties properties = new KeycloakProperties(null, null, "gateway", "", null);

        assertThat(properties.toString()).contains("clientSecret=none");
    }
}

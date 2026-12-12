package com.elioo.gateway.auth.keycloak;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** {@code elioo.gateway.auth.keycloak.*}: the client secret never reaches a log line through the record's text (D17, P32). */
@DisplayName("KeycloakProperties")
class KeycloakPropertiesTest {

    @Test
    @DisplayName("toString hides the secret")
    void toStringHidesTheSecret() {
        KeycloakProperties properties = new KeycloakProperties(URI.create("https://id.example.test/realms/main"),
                URI.create("http://keycloak:8080/realms/main"), "gateway", "s3cr3t-value",
                URI.create("https://gateway.example.test"));

        assertThat(properties.toString()).doesNotContain("s3cr3t-value").contains("clientSecret=***")
                .contains("clientId=gateway");
    }

    @Test
    @DisplayName("toString shows none for a blank secret")
    void toStringShowsNoneForABlankSecret() {
        KeycloakProperties properties = new KeycloakProperties(null, null, "gateway", "", null);

        assertThat(properties.toString()).contains("clientSecret=none");
    }
}

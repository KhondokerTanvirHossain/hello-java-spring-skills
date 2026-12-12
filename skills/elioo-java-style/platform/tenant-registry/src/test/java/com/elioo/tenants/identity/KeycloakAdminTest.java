package com.elioo.tenants.identity;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.tenants.config.RegistryProperties.Keycloak;
import com.elioo.tenants.lifecycle.StepFailedException;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.stubbing.Scenario;

@DisplayName("KeycloakAdmin")
class KeycloakAdminTest {

    private static final String SIGN_IN = "/realms/master/protocol/openid-connect/token";

    private WireMockServer server;
    private KeycloakAdmin admin;

    @BeforeEach
    void start() {
        server = new WireMockServer(WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort());
        server.start();
        // The URL ends in a slash, as an operator may write it: no path the registry adds has two.
        Keycloak settings = new Keycloak("http://127.0.0.1:" + server.port() + "/", "master", "admin", "pw-kc-admin", "shared", "t-",
                "tenants.internal", "/work/overlay.env", "/opt/overlay", "/opt/keycloak/bin/kcadm.sh", null, null, "admin",
                List.of("doctor"), "https://{host}");
        admin = new KeycloakAdmin(settings, Clock.systemUTC());
        // The first sign-in answers a token the server stops taking (a revoked session); the next ones a good token.
        server.stubFor(post(urlEqualTo(SIGN_IN)).inScenario("sign-in").whenScenarioStateIs(Scenario.STARTED)
                .willReturn(token("revoked")).willSetStateTo("again"));
        server.stubFor(post(urlEqualTo(SIGN_IN)).inScenario("sign-in").whenScenarioStateIs("again").willReturn(token("good")));
        server.stubFor(get(urlEqualTo("/admin/realms/acme")).withHeader("Authorization", equalTo("Bearer revoked"))
                .willReturn(aResponse().withStatus(401)));
        server.stubFor(get(urlEqualTo("/admin/realms/acme")).withHeader("Authorization", equalTo("Bearer good"))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody("{\"realm\":\"acme\"}")));
        server.stubFor(get(urlEqualTo("/admin/realms/locked")).willReturn(aResponse().withStatus(401)));
    }

    @AfterEach
    void stop() {
        server.stop();
    }

    private static ResponseDefinitionBuilder token(String value) {
        return aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                .withBody("{\"access_token\":\"" + value + "\",\"expires_in\":300}");
    }

    @Test
    @DisplayName("a 401 before the token's expiry drops the token and signs in again, once, and the call goes through")
    void signsInAgainOnA401() {
        assertThat(admin.realmExists("acme")).isTrue();
        server.verify(2, postRequestedFor(urlEqualTo(SIGN_IN)));
        // The fresh token is kept.
        assertThat(admin.realmExists("acme")).isTrue();
        server.verify(2, postRequestedFor(urlEqualTo(SIGN_IN)));
    }

    @Test
    @DisplayName("a call still 401 after the new sign-in fails with the status, and signs in no more than once again")
    void a401AfterTheNewSignInFails() {
        assertThatThrownBy(() -> admin.realmExists("locked")).isInstanceOf(StepFailedException.class)
                .hasMessage("keycloak read realm answered 401");
        server.verify(2, postRequestedFor(urlEqualTo(SIGN_IN)));
    }
}

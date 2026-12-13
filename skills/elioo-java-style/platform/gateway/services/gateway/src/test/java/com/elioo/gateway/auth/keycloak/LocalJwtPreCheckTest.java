package com.elioo.gateway.auth.keycloak;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Duration;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.elioo.gateway.auth.AuthProperties;
import com.elioo.gateway.auth.TokenVerdict;
import com.elioo.gateway.support.FakeKeycloak;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

class LocalJwtPreCheckTest {

    private WireMockServer server;
    private FakeKeycloak keycloak;
    private LocalJwtPreCheck preCheck;

    @BeforeEach
    void start() {
        server = new WireMockServer(WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort());
        server.start();
        keycloak = new FakeKeycloak(server, server.baseUrl() + "/realms/demo");
        keycloak.publishKeys();
        KeycloakEndpoints endpoints = KeycloakEndpoints.of(
                URI.create("https://auth.example/realms/demo"), URI.create(server.baseUrl()));
        preCheck = KeycloakAuthConfig.preCheck(endpoints, KeycloakAuthConfig.introspectionClient(
                new AuthProperties.Introspection(Duration.ofMillis(300), Duration.ofSeconds(1), 200,
                        Duration.ofMillis(500), 1000)));
    }

    @AfterEach
    void stop() {
        server.stop();
    }

    private Optional<TokenVerdict> check(String token) {
        return preCheck.check(token).block(Duration.ofSeconds(5));
    }

    @Test
    void validTokenIsLocallyFine() {
        assertThat(check(keycloak.signAccessToken("u1"))).isEmpty();
    }

    @Test
    void expiredJwtSparesTheAuthServer() {
        assertThat(check(keycloak.signAccessToken("u1", Duration.ofMinutes(-10))))
                .contains(new TokenVerdict.Inactive("expired"));

        server.verify(0, postRequestedFor(urlEqualTo(FakeKeycloak.INTROSPECT_PATH)));
    }

    @Test
    void garbageTokenSparesTheAuthServer() {
        assertThat(check("abc")).contains(new TokenVerdict.Inactive("malformed"));

        server.verify(0, postRequestedFor(urlEqualTo(FakeKeycloak.INTROSPECT_PATH)));
    }

    @Test
    void wrongSignature() {
        assertThat(check(keycloak.signWithUnknownKey("u1"))).contains(new TokenVerdict.Inactive("signature"));
    }

    @Test
    void keySetDownIsUnavailable() {
        server.resetAll();
        server.stubFor(get(urlEqualTo(FakeKeycloak.CERTS_PATH)).willReturn(aResponse().withStatus(500)));

        assertThat(check(keycloak.signAccessToken("u1"))).contains(new TokenVerdict.Unavailable("keys"));
    }

    /** The realm is gone (Keycloak answers 404): the auth server is up, so the breaker must not count it. */
    @Test
    void keySetRefusedIsUnavailableRefused() {
        server.resetAll();
        server.stubFor(get(urlEqualTo(FakeKeycloak.CERTS_PATH)).willReturn(aResponse().withStatus(404)));

        assertThat(check(keycloak.signAccessToken("u1")))
                .contains(new TokenVerdict.Unavailable(TokenVerdict.Unavailable.REFUSED));
    }

    @Test
    void keyRotationRefetches() {
        assertThat(check(keycloak.signAccessToken("u1"))).isEmpty();

        keycloak.rotate();
        keycloak.publishKeys();

        assertThat(check(keycloak.signAccessToken("u1"))).isEmpty();
    }
}

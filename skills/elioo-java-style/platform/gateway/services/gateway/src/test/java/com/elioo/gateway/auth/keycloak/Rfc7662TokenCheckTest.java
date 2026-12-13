package com.elioo.gateway.auth.keycloak;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.time.Duration;
import java.util.Base64;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import com.elioo.gateway.auth.AuthProperties;
import com.elioo.gateway.auth.TokenClaims;
import com.elioo.gateway.auth.TokenVerdict;
import com.elioo.gateway.support.FakeKeycloak;
import com.elioo.gateway.support.HeldPort;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

class Rfc7662TokenCheckTest {

    private static WireMockServer server;
    private static FakeKeycloak keycloak;
    private static Rfc7662TokenCheck check;
    private static String token;

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(Rfc7662TokenCheck.class);

    @BeforeAll
    static void start() {
        server = new WireMockServer(WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort());
        server.start();
        String base = server.baseUrl();
        keycloak = new FakeKeycloak(server, base + "/realms/demo");
        KeycloakEndpoints endpoints = KeycloakEndpoints.of(
                URI.create("https://auth.example/realms/demo"), URI.create(base));
        var client = KeycloakAuthConfig.introspectionClient(new AuthProperties.Introspection(
                Duration.ofMillis(300), Duration.ofSeconds(1), 200, Duration.ofMillis(500), 1000));
        check = new Rfc7662TokenCheck(client, endpoints, "demo-gateway", "s3cret",
                KeycloakAuthConfig.preCheck(endpoints, client));
        token = keycloak.signAccessToken("u1");
    }

    @AfterAll
    static void stop() {
        server.stop();
    }

    @BeforeEach
    void reset() {
        server.resetAll();
        keycloak.publishKeys();
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(logs);
    }

    private void introspects(int status, String body) {
        server.stubFor(post(urlEqualTo(FakeKeycloak.INTROSPECT_PATH)).willReturn(aResponse()
                .withStatus(status).withHeader("Content-Type", "application/json").withBody(body)));
    }

    private TokenVerdict verdict() {
        return check.check(token).block(Duration.ofSeconds(5));
    }

    @Test
    void activeWithSub() {
        introspects(200, "{\"active\":true,\"sub\":\"u1\"}");

        assertThat(verdict()).isEqualTo(new TokenVerdict.Active("u1"));
    }

    @Test
    void claimsNoneByDefault() {
        introspects(200, "{\"active\":true,\"sub\":\"u1\",\"tenant_id\":\"acme\",\"iss\":\"x\"}");

        assertThat(((TokenVerdict.Active) verdict()).claims()).isEqualTo(TokenClaims.NONE);
    }

    @Test
    void claimsReadWhenAsked() {
        introspects(200, "{\"active\":true,\"sub\":\"u1\",\"iss\":\"https://auth.example/realms/demo\","
                + "\"azp\":\"web\",\"tenant_id\":\"acme\",\"tenant_mode\":\"organization\","
                + "\"organization\":{\"acme\":{\"id\":\"o-1\"}}}");
        KeycloakEndpoints endpoints = KeycloakEndpoints.of(
                URI.create("https://auth.example/realms/demo"), URI.create(server.baseUrl()));
        var client = KeycloakAuthConfig.introspectionClient(new AuthProperties.Introspection(
                Duration.ofMillis(300), Duration.ofSeconds(1), 200, Duration.ofMillis(500), 1000));
        Rfc7662TokenCheck reading = new Rfc7662TokenCheck(client, endpoints, "demo-gateway", "s3cret",
                KeycloakAuthConfig.preCheck(endpoints, client), true);

        TokenVerdict.Active active = (TokenVerdict.Active) reading.check(token).block(Duration.ofSeconds(5));

        assertThat(active.sub()).isEqualTo("u1");
        assertThat(active.claims()).isEqualTo(new TokenClaims("https://auth.example/realms/demo", "web", "acme",
                "organization", java.util.Set.of("o-1")));
    }

    @Test
    void inactive() {
        introspects(200, "{\"active\":false}");

        assertThat(verdict()).isInstanceOf(TokenVerdict.Inactive.class);
    }

    @Test
    void activeWithoutSubIsInactive() {
        introspects(200, "{\"active\":true}");

        assertThat(verdict()).isInstanceOf(TokenVerdict.Inactive.class);
    }

    /** A 4xx is the auth server refusing the gateway itself: unavailable, and marked so the breaker skips it. */
    @Test
    void unavailableOn401() {
        introspects(401, "{\"error\":\"unauthorized_client\"}");

        assertThat(verdict()).isEqualTo(new TokenVerdict.Unavailable(TokenVerdict.Unavailable.REFUSED));
    }

    @Test
    void unavailableOn403() {
        introspects(403, "{}");

        assertThat(verdict()).isEqualTo(new TokenVerdict.Unavailable(TokenVerdict.Unavailable.REFUSED));
    }

    @Test
    void unavailableOn500() {
        introspects(500, "boom");

        assertThat(verdict()).isEqualTo(new TokenVerdict.Unavailable("introspection"));
    }

    @Test
    void unavailableOnTimeout() {
        server.stubFor(post(urlEqualTo(FakeKeycloak.INTROSPECT_PATH)).willReturn(aResponse()
                .withStatus(200).withFixedDelay(1500).withBody("{\"active\":true,\"sub\":\"u1\"}")));

        long start = System.nanoTime();
        TokenVerdict verdict = verdict();

        assertThat(verdict).isInstanceOf(TokenVerdict.Unavailable.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(1300));
    }

    @Test
    void unavailableOnConnectionRefused() throws IOException {
        // A held port that never listens: the key set is fetched from the live server, the introspection from a dead one.
        try (Socket held = HeldPort.hold()) {
            URI dead = URI.create("http://" + HeldPort.address(held));
            KeycloakEndpoints live = KeycloakEndpoints.of(URI.create("https://auth.example/realms/demo"),
                    URI.create(server.baseUrl()));
            KeycloakEndpoints refused = KeycloakEndpoints.of(URI.create("https://auth.example/realms/demo"), dead);
            var client = KeycloakAuthConfig.introspectionClient(new AuthProperties.Introspection(
                    Duration.ofMillis(300), Duration.ofSeconds(1), 200, Duration.ofMillis(500), 1000));
            Rfc7662TokenCheck broken = new Rfc7662TokenCheck(client, refused, "demo-gateway", "s3cret",
                    KeycloakAuthConfig.preCheck(live, client));

            assertThat(broken.check(token).block(Duration.ofSeconds(5)))
                    .isEqualTo(new TokenVerdict.Unavailable("introspection"));
        }
    }

    @Test
    void unavailableOnNonJson200() {
        server.stubFor(post(urlEqualTo(FakeKeycloak.INTROSPECT_PATH)).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "text/html").withBody("<html>login</html>")));

        assertThat(verdict()).isInstanceOf(TokenVerdict.Unavailable.class);
    }

    @Test
    void sendsClientCredentialsAsBasic() {
        introspects(200, "{\"active\":true,\"sub\":\"u1\"}");

        verdict();

        String basic = "Basic " + Base64.getEncoder().encodeToString("demo-gateway:s3cret".getBytes());
        server.verify(postRequestedFor(urlEqualTo(FakeKeycloak.INTROSPECT_PATH))
                .withHeader("Authorization", equalTo(basic))
                .withRequestBody(WireMock.containing("token=" + token))
                .withRequestBody(WireMock.containing("token_type_hint=access_token")));
    }

    @Test
    void noCacheTwoChecksTwoCalls() {
        introspects(200, "{\"active\":true,\"sub\":\"u1\"}");

        verdict();
        verdict();

        server.verify(2, postRequestedFor(urlEqualTo(FakeKeycloak.INTROSPECT_PATH)));
    }

    @Test
    void logsErrorOnUnavailableWithoutToken() {
        introspects(500, "secret-body");

        verdict();

        assertThat(logs.list).hasSize(1);
        ILoggingEvent event = logs.list.get(0);
        assertThat(event.getLevel()).isEqualTo(Level.ERROR);
        assertThat(event.getFormattedMessage()).doesNotContain(token).doesNotContain("secret-body")
                .contains("5xx");
    }

    /** A check with a key cache of its own, so a test can break the key set without touching the others. */
    private static Rfc7662TokenCheck freshCheck() {
        KeycloakEndpoints endpoints = KeycloakEndpoints.of(
                URI.create("https://auth.example/realms/demo"), URI.create(server.baseUrl()));
        var client = KeycloakAuthConfig.introspectionClient(new AuthProperties.Introspection(
                Duration.ofMillis(300), Duration.ofSeconds(1), 200, Duration.ofMillis(500), 1000));
        return new Rfc7662TokenCheck(client, endpoints, "demo-gateway", "s3cret",
                KeycloakAuthConfig.preCheck(endpoints, client));
    }

    @Test
    void expiredTokenIsInactiveWithoutAskingTheAuthServer() {
        introspects(200, "{\"active\":true,\"sub\":\"u1\"}");

        TokenVerdict verdict = freshCheck().check(keycloak.signAccessToken("u1", Duration.ofMinutes(-10)))
                .block(Duration.ofSeconds(5));

        assertThat(verdict).isEqualTo(new TokenVerdict.Inactive("expired"));
        server.verify(0, postRequestedFor(urlEqualTo(FakeKeycloak.INTROSPECT_PATH)));
    }

    @Test
    void garbageTokenIsInactiveWithoutAskingTheAuthServer() {
        introspects(200, "{\"active\":true,\"sub\":\"u1\"}");

        TokenVerdict verdict = freshCheck().check("abc").block(Duration.ofSeconds(5));

        assertThat(verdict).isEqualTo(new TokenVerdict.Inactive("malformed"));
        server.verify(0, postRequestedFor(urlEqualTo(FakeKeycloak.INTROSPECT_PATH)));
    }

    @Test
    void keySetDownIsUnavailableWithoutAskingTheAuthServer() {
        introspects(200, "{\"active\":true,\"sub\":\"u1\"}");
        server.stubFor(WireMock.get(urlEqualTo(FakeKeycloak.CERTS_PATH)).willReturn(aResponse().withStatus(500)));

        TokenVerdict verdict = freshCheck().check(token).block(Duration.ofSeconds(5));

        assertThat(verdict).isEqualTo(new TokenVerdict.Unavailable("keys"));
        server.verify(0, postRequestedFor(urlEqualTo(FakeKeycloak.INTROSPECT_PATH)));
    }

    @Test
    void nonJsonKeySetIsUnavailableNotInactive() {
        introspects(200, "{\"active\":true,\"sub\":\"u1\"}");
        server.stubFor(WireMock.get(urlEqualTo(FakeKeycloak.CERTS_PATH)).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody("not json")));

        TokenVerdict verdict = freshCheck().check(token).block(Duration.ofSeconds(5));

        assertThat(verdict).isEqualTo(new TokenVerdict.Unavailable("keys"));
        server.verify(0, postRequestedFor(urlEqualTo(FakeKeycloak.INTROSPECT_PATH)));
    }
}

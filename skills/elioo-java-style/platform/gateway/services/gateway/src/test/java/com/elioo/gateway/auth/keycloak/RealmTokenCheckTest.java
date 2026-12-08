package com.elioo.gateway.auth.keycloak;

import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.elioo.gateway.auth.AuthProperties;
import com.elioo.gateway.auth.TokenVerdict;
import com.elioo.gateway.support.FakeKeycloak;
import com.elioo.gateway.tenant.TenantDirectory;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class RealmTokenCheckTest {

    private static final String PUBLIC = "https://auth.example/realms/";

    private static WireMockServer server;
    private static FakeKeycloak demo;
    private static FakeKeycloak acme;
    private static RealmTokenCheck check;
    private static final TenantDirectory DIRECTORY = new TenantDirectory(new SimpleMeterRegistry());

    @BeforeAll
    static void start() {
        server = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        server.start();
        // The tokens' issuers are the public ones, as Keycloak puts them in; the calls go to WireMock.
        demo = new FakeKeycloak(server, PUBLIC + "demo", "demo");
        acme = new FakeKeycloak(server, PUBLIC + "t-acme", "t-acme");
        KeycloakEndpoints shared = KeycloakEndpoints.of(URI.create(PUBLIC + "demo"), URI.create(server.baseUrl()));
        var client = KeycloakAuthConfig.introspectionClient(new AuthProperties.Introspection(
                Duration.ofMillis(300), Duration.ofSeconds(1), 200, Duration.ofMillis(500), 1000));
        KnownRealms realms = realm -> realm.equals("demo") || DIRECTORY.knownRealm(realm);
        check = new RealmTokenCheck(shared, realms, realm -> {
            KeycloakEndpoints endpoints = shared.forRealm(realm);
            return new Rfc7662TokenCheck(client, endpoints, "demo-gateway", "s3cret",
                    KeycloakAuthConfig.preCheck(endpoints, client), true);
        });
    }

    @AfterAll
    static void stop() {
        server.stop();
    }

    @BeforeEach
    void reset() {
        server.resetAll();
        demo.publishKeys();
        acme.publishKeys();
        apply("acme", "active", "t-acme");
    }

    private static void apply(String id, String status, String realm) {
        DIRECTORY.apply(id, ("{\"id\":\"" + id + "\",\"status\":\"" + status + "\",\"modes\":[\"realm\"],"
                + "\"identity\":{\"realm\":\"" + realm + "\",\"organizationId\":null,\"clientIds\":[]},"
                + "\"hosts\":[],\"updatedAt\":\"2026-12-08T09:30:00Z\"}").getBytes(StandardCharsets.UTF_8));
    }

    private static TokenVerdict verdict(String token) {
        return check.check(token).block(Duration.ofSeconds(5));
    }

    @Test
    void introspectsAgainstTheIssuersRealm() {
        String token = acme.signAccessToken("u1");
        acme.stubIntrospection(token, Map.of("active", true, "sub", "u1", "iss", PUBLIC + "t-acme",
                "tenant_id", "acme", "tenant_mode", "realm"));

        TokenVerdict.Active active = (TokenVerdict.Active) verdict(token);

        assertThat(active.sub()).isEqualTo("u1");
        assertThat(active.claims().tenantId()).isEqualTo("acme");
        server.verify(1, postRequestedFor(urlEqualTo(acme.introspectPath())));
        server.verify(0, postRequestedFor(urlEqualTo(demo.introspectPath())));
    }

    @Test
    void theSharedRealmIsAskedToo() {
        String token = demo.signAccessToken("u2");
        demo.stubIntrospection(token, Map.of("active", true, "sub", "u2", "iss", PUBLIC + "demo"));

        assertThat(verdict(token)).isInstanceOf(TokenVerdict.Active.class);
        server.verify(0, postRequestedFor(urlEqualTo(acme.introspectPath())));
    }

    @Test
    void unknownRealmIsInactiveWithoutCall() {
        FakeKeycloak other = new FakeKeycloak(server, PUBLIC + "t-nobody", "t-nobody");
        other.publishKeys();

        assertThat(verdict(other.signAccessToken("u1"))).isEqualTo(new TokenVerdict.Inactive("issuer"));
        server.verify(0, postRequestedFor(urlEqualTo(other.introspectPath())));
    }

    @Test
    void removedRealmIsRefusedWithoutIntrospection() {
        apply("acme", "removed", "t-acme");
        String token = acme.signAccessToken("u1");
        acme.stubIntrospection(token, Map.of("active", true, "sub", "u1", "iss", PUBLIC + "t-acme"));

        assertThat(verdict(token)).isEqualTo(new TokenVerdict.Inactive("issuer"));
        server.verify(0, postRequestedFor(urlEqualTo(acme.introspectPath())));
    }

    @Test
    void otherHostIssuerRefused() {
        String token = acme.signAccessToken("u1", Map.of("iss", "https://evil.example/realms/t-acme"));
        acme.stubIntrospection(token, Map.of("active", true, "sub", "u1", "iss", "https://evil.example/realms/t-acme"));

        assertThat(verdict(token)).isEqualTo(new TokenVerdict.Inactive("issuer"));
        server.verify(0, postRequestedFor(urlEqualTo(acme.introspectPath())));
    }

    @Test
    void realmNamesWithSlashesOrDotsAreRefused() {
        for (String iss : List.of(PUBLIC + "t-acme/x", PUBLIC + "demo/../t-acme", PUBLIC + "t%2Facme", PUBLIC,
                PUBLIC + "t-acme/")) {
            String token = acme.signAccessToken("u1", Map.of("iss", iss));
            assertThat(verdict(token)).as(iss).isEqualTo(new TokenVerdict.Inactive("issuer"));
        }
        server.verify(0, postRequestedFor(urlEqualTo(acme.introspectPath())));
        server.verify(0, postRequestedFor(urlEqualTo(demo.introspectPath())));
    }

    @Test
    void garbageTokenIsMalformed() {
        assertThat(verdict("abc")).isEqualTo(new TokenVerdict.Inactive("malformed"));
        assertThat(verdict("a.b.c")).isEqualTo(new TokenVerdict.Inactive("malformed"));
        assertThat(server.getAllServeEvents()).isEmpty();
    }

    @Test
    void answerIssuerMustMatch() {
        String token = acme.signAccessToken("u1");
        acme.stubIntrospection(token, Map.of("active", true, "sub", "u1", "iss", PUBLIC + "demo"));

        assertThat(verdict(token)).isEqualTo(new TokenVerdict.Inactive("issuer"));
    }

    @Test
    void answerWithoutIssuerIsInactive() {
        String token = acme.signAccessToken("u1");
        acme.stubIntrospection(token, Map.of("active", true, "sub", "u1"));

        assertThat(verdict(token)).isEqualTo(new TokenVerdict.Inactive("issuer"));
    }

    @Test
    void noCacheTwoChecksTwoCalls() {
        String token = acme.signAccessToken("u1");
        acme.stubIntrospection(token, Map.of("active", true, "sub", "u1", "iss", PUBLIC + "t-acme"));

        verdict(token);
        verdict(token);

        server.verify(2, postRequestedFor(urlEqualTo(acme.introspectPath())));
    }
}

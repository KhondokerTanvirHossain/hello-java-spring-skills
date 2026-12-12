package com.elioo.gateway.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import com.elioo.gateway.support.FakeKeycloak;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

/**
 * The base of every gateway integration test: the whole application on a random port, two
 * services and a Keycloak played by WireMock, and a real Redis. WireMock and Redis start once for
 * the whole suite; a test that stubs a server resets it first with {@link #resetServers()}. Every
 * request runs the real security chains: a route that needs a token gets one from
 * {@link #activeToken(String)}.
 */
@SpringBootTest(webEnvironment = RANDOM_PORT)
@AutoConfigureWebTestClient
@ActiveProfiles("it")
public abstract class AbstractGatewayIntegrationTest {

    protected static final WireMockServer appointment = start();
    protected static final WireMockServer healthRecord = start();
    protected static final WireMockServer keycloak = start();
    protected static final GenericContainer<?> redis = startRedis();
    /** The realm's issuer as the browser sees it (application-it.yml), and its one signing key for the suite. */
    protected static final String ISSUER = "https://auth.it.example/realms/demo";
    protected static final FakeKeycloak fakeKeycloak = new FakeKeycloak(keycloak, ISSUER);

    @Autowired
    protected WebTestClient client;

    private static WireMockServer start() {
        WireMockServer server = new WireMockServer(WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort());
        server.start();
        return server;
    }

    private static GenericContainer<?> startRedis() {
        GenericContainer<?> container = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
                .withExposedPorts(6379);
        container.start();
        return container;
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("it.appointment.url", appointment::baseUrl);
        r.add("it.health-record.url", healthRecord::baseUrl);
        r.add("it.keycloak.url", keycloak::baseUrl);
        r.add("spring.data.redis.host", redis::getHost);
        r.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }

    /**
     * A token Keycloak calls active for {@code sub}: signed by the realm's key (published, for the local
     * pre-check) and answered {@code active: true} by introspection (with the realm's {@code iss},
     * which a tenancy gateway demands). Stub again after a reset.
     */
    protected static String activeToken(String sub) {
        String token = fakeKeycloak.signAccessToken(sub);
        fakeKeycloak.publishKeys();
        keycloak.stubFor(post(urlEqualTo(FakeKeycloak.INTROSPECT_PATH))
                .withRequestBody(containing("token=" + token))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                        .withBody("{\"active\":true,\"sub\":\"" + sub + "\",\"iss\":\"" + ISSUER + "\"}")));
        return token;
    }

    /**
     * Empties the suite's Redis. A test that runs rate limits with small buckets calls it before and after,
     * so no other test inherits its half-empty buckets (tests run one at a time).
     */
    protected static void flushRedis() {
        try {
            redis.execInContainer("redis-cli", "flushall");
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Forgets every stub and every recorded request, so one test never sees another's. */
    protected static void resetServers() {
        appointment.resetAll();
        healthRecord.resetAll();
        keycloak.resetAll();
    }
}

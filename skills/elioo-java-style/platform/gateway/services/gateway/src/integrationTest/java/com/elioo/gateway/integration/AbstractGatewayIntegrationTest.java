package com.elioo.gateway.integration;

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

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

/**
 * The base of every gateway integration test: the whole application on a random port, two
 * services and a Keycloak played by WireMock, and a real Redis. WireMock and Redis start once for
 * the whole suite; a test that stubs a server resets it first with {@link #resetServers()}.
 */
@SpringBootTest(webEnvironment = RANDOM_PORT)
@AutoConfigureWebTestClient
@ActiveProfiles("it")
public abstract class AbstractGatewayIntegrationTest {

    protected static final WireMockServer appointment = start();
    protected static final WireMockServer healthRecord = start();
    protected static final WireMockServer keycloak = start();
    protected static final GenericContainer<?> redis = startRedis();

    @Autowired
    protected WebTestClient client;

    private static WireMockServer start() {
        WireMockServer server = new WireMockServer(WireMockConfiguration.options().dynamicPort());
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

    /** Forgets every stub and every recorded request, so one test never sees another's. */
    protected static void resetServers() {
        appointment.resetAll();
        healthRecord.resetAll();
        keycloak.resetAll();
    }
}

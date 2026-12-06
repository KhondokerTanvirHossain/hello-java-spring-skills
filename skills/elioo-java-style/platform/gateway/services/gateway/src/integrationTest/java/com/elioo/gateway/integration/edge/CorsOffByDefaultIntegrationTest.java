package com.elioo.gateway.integration.edge;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;

import java.net.URI;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;

import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;

/** CORS is off unless an allowlist is configured. */
class CorsOffByDefaultIntegrationTest extends AbstractGatewayIntegrationTest {

    private static final String PATH = "/api/v2/appointment/patient/x";

    @LocalServerPort
    private int port;

    @BeforeEach
    void reset() {
        resetServers();
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    @Test
    void corsOffByDefault() {
        client.get().uri(uri(PATH)).header("Origin", "https://app.it.example")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + activeToken("u1")).exchange().expectStatus().isOk()
                .expectHeader().doesNotExist("Access-Control-Allow-Origin")
                .expectHeader().doesNotExist("Access-Control-Expose-Headers");
        client.options().uri(uri(PATH)).header("Origin", "https://app.it.example")
                .header("Access-Control-Request-Method", "POST").exchange()
                .expectHeader().doesNotExist("Access-Control-Allow-Origin");
    }
}

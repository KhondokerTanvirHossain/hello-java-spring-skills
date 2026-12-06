package com.elioo.gateway.integration.edge;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;

import java.net.URI;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;

import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;

/** CORS is off unless an allowlist is configured. */
@Import(CorsOffByDefaultIntegrationTest.OpenSecurity.class)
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
        client.get().uri(uri(PATH)).header("Origin", "https://app.it.example").exchange().expectStatus().isOk()
                .expectHeader().doesNotExist("Access-Control-Allow-Origin")
                .expectHeader().doesNotExist("Access-Control-Expose-Headers");
        client.options().uri(uri(PATH)).header("Origin", "https://app.it.example")
                .header("Access-Control-Request-Method", "POST").exchange()
                .expectHeader().doesNotExist("Access-Control-Allow-Origin");
    }

    @TestConfiguration
    static class OpenSecurity {
        @Bean
        SecurityWebFilterChain open(ServerHttpSecurity http) {
            return http.csrf(ServerHttpSecurity.CsrfSpec::disable)
                    .headers(ServerHttpSecurity.HeaderSpec::disable)
                    .authorizeExchange(e -> e.anyExchange().permitAll()).build();
        }
    }
}

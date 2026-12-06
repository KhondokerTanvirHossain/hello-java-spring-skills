package com.elioo.gateway.integration.trace;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;
import com.github.tomakehurst.wiremock.http.Fault;

import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

/** One line per request on stdout, JSON, with the fields the platform searches on and nothing a client sent. */
@ExtendWith(OutputCaptureExtension.class)
@Import(AccessLineIntegrationTest.OpenSecurity.class)
class AccessLineIntegrationTest extends AbstractGatewayIntegrationTest {

    private static final String PATH = "/api/v2/appointment/patient/bookings/3f9c1e0a-1b2c-4d5e-8f90-123456789abc";

    @LocalServerPort
    private int port;

    @BeforeEach
    void reset() {
        resetServers();
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(201).withBody("ok")));
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private static List<String> accessLines(CapturedOutput output) {
        return Arrays.stream(output.getAll().split("\n")).filter(line -> line.contains("\"message\":\"access ")).toList();
    }

    @Test
    void oneAccessLinePerRequest(CapturedOutput output) {
        EntityExchangeResult<byte[]> result = client.get().uri(uri(PATH))
                .header("trace-id", "client-7").exchange().expectStatus().isCreated()
                .expectBody().returnResult();
        String traceId = result.getResponseHeaders().getFirst("Trace-Id");

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(accessLines(output)).hasSize(1));
        String line = accessLines(output).get(0);
        assertThat(line).contains("\"method\":\"GET\"")
                .contains("\"routeId\":\"appointment\"")
                .contains("\"path\":\"/api/v2/appointment/patient/bookings/{id}\"")
                .contains("\"status\":201")
                .containsPattern("\"durationMs\":\\d+")
                .contains("\"traceId\":\"" + traceId + "\"")
                .contains("\"client-request-id\":\"client-7\"")
                .contains("\"clientIp\":\"127.0.0.1\"");
        assertThat(line.split("\"traceId\"", -1)).as("traceId appears once").hasSize(2);
    }

    @Test
    void refusedRequestHasItsLineToo(CapturedOutput output) {
        client.get().uri(uri("/nothing/here")).exchange().expectStatus().isNotFound();

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(accessLines(output)).hasSize(1));
        assertThat(accessLines(output).get(0)).contains("\"status\":404").contains("\"path\":\"/nothing/here\"");
    }

    @Test
    void brokenUpstreamResponseHasExactlyOneLine(CapturedOutput output) {
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("partial body")
                .withFault(Fault.MALFORMED_RESPONSE_CHUNK)));

        try {
            client.get().uri(uri(PATH)).exchange().returnResult(String.class).getResponseBody().blockLast();
        } catch (RuntimeException expected) {
            // the client sees the broken body; the line is what is asserted
        }

        await().during(Duration.ofMillis(700)).atMost(Duration.ofSeconds(8))
                .untilAsserted(() -> assertThat(accessLines(output)).hasSize(1));
        assertThat(accessLines(output).get(0)).contains("\"routeId\":\"appointment\"");
    }

    @Test
    void clientThatLeavesWhileTheServiceIsSlowStillHasExactlyOneLine(CapturedOutput output) {
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withFixedDelay(1500)));

        HttpClient.create().get().uri(uri(PATH)).response()
                .timeout(Duration.ofMillis(300)).onErrorResume(error -> Mono.empty()).block();

        await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(10))
                .untilAsserted(() -> assertThat(accessLines(output)).hasSize(1));
    }

    @Test
    void accessLineNeverHasQueryOrHeaderValues(CapturedOutput output) {
        client.get().uri(uri(PATH + "?name=secret")).header("Authorization", "Bearer x-token-value")
                .header("X-Custom", "custom-header-value").exchange().expectStatus().isCreated();

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(accessLines(output)).hasSize(1));
        assertThat(output.getAll()).doesNotContain("name=secret").doesNotContain("secret")
                .doesNotContain("x-token-value").doesNotContain("custom-header-value");
    }

    @TestConfiguration
    static class OpenSecurity {

        @Bean
        SecurityWebFilterChain openSecurity(ServerHttpSecurity http) {
            return http.authorizeExchange(e -> e.anyExchange().permitAll())
                    .csrf(ServerHttpSecurity.CsrfSpec::disable)
                    .build();
        }
    }
}

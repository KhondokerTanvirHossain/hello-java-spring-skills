package com.elioo.gateway.integration.limit;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;
import com.elioo.gateway.support.FakeKeycloak;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import reactor.core.publisher.Flux;
import reactor.netty.http.client.HttpClient;

/**
 * The body limit (1 MB, and 4 MB on one configured upload route) on Content-Length and on chunked bodies,
 * ahead of the token check; and Netty's own header and URI limits, whose refusals are plain, outside the envelope.
 */
class SizeLimitIntegrationTest extends AbstractGatewayIntegrationTest {

    private static final String PATH = "/api/v2/appointment/patient/x";
    private static final String UPLOAD_PATH = "/api/v2/appointment/patient/upload/x";
    private static final int CHUNK = 100_000;

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void uploadLimit(DynamicPropertyRegistry r) {
        r.add("elioo.gateway.services.appointment.body-limits[POST /api/v2/appointment/patient/upload/**]", () -> "4MB");
    }

    @BeforeEach
    void reset() {
        flushRedis();
        resetServers();
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
    }

    @AfterEach
    void clean() {
        flushRedis();
    }

    private record Answer(int status, String body, HttpHeaders headers) {
    }

    /** A raw Reactor Netty request, chunked ({@code chunks} of 100 KB, no Content-Length). */
    private Answer chunked(String path, int chunks, String bearer) {
        Flux<ByteBuf> body = Flux.range(0, chunks).map(i -> ByteBufAllocator.DEFAULT.buffer(CHUNK).writeZero(CHUNK));
        return HttpClient.create().headers(h -> h.set(HttpHeaders.AUTHORIZATION, "Bearer " + bearer))
                .post().uri("http://127.0.0.1:" + port + path).send(body)
                .responseSingle((response, content) -> content.asString().defaultIfEmpty("")
                        .map(text -> new Answer(response.status().code(), text, copy(response.responseHeaders()))))
                .block(Duration.ofSeconds(20));
    }

    private static HttpHeaders copy(io.netty.handler.codec.http.HttpHeaders netty) {
        HttpHeaders headers = new HttpHeaders();
        netty.forEach(entry -> headers.add(entry.getKey(), entry.getValue()));
        return headers;
    }

    @Test
    void contentLengthOverLimitIs413WithoutTokenCheckOrCall() {
        client.post().uri("http://127.0.0.1:" + port + PATH).header(HttpHeaders.AUTHORIZATION, "Bearer x")
                .bodyValue(new byte[1024 * 1024 + 1]).exchange()
                .expectStatus().isEqualTo(413)
                .expectHeader().exists("Trace-Id")
                .expectBody().jsonPath("$.error.code").isEqualTo("PAYLOAD_TOO_LARGE");

        keycloak.verify(0, postRequestedFor(urlEqualTo(FakeKeycloak.INTROSPECT_PATH)));
        assertThat(appointment.findAll(anyRequestedFor(anyUrl()))).isEmpty();
    }

    @Test
    void chunkedBodyOverLimitIs413() {
        Answer answer = chunked(PATH, 15, activeToken("u1"));

        assertThat(answer.status()).isEqualTo(413);
        assertThat(answer.body()).contains("PAYLOAD_TOO_LARGE");
    }

    @Test
    void chunkedBodyUnderLimitPasses() {
        Answer answer = chunked(PATH, 5, activeToken("u1"));

        assertThat(answer.status()).isEqualTo(200);
        assertThat(appointment.findAll(anyRequestedFor(anyUrl()))).hasSize(1);
        assertThat(appointment.findAll(anyRequestedFor(anyUrl())).get(0).getBody()).hasSize(5 * CHUNK);
    }

    @Test
    void routeOverrideAllowsLargerUpload() {
        String token = activeToken("u1");

        assertThat(chunked(UPLOAD_PATH, 30, token).status()).isEqualTo(200);   // 3 MB, over the default 1 MB
        assertThat(chunked(UPLOAD_PATH, 45, token).status()).isEqualTo(413);   // 4.5 MB, over the route's 4 MB
        assertThat(chunked(PATH, 30, token).status()).isEqualTo(413);          // the same 3 MB elsewhere
    }

    @Test
    void headersOver16KbIs431Plain() {
        Answer answer = HttpClient.create().headers(h -> h.set("X-Padding", "a".repeat(17 * 1024)))
                .get().uri("http://127.0.0.1:" + port + PATH)
                .responseSingle((response, content) -> content.asString().defaultIfEmpty("")
                        .map(text -> new Answer(response.status().code(), text, copy(response.responseHeaders()))))
                .block(Duration.ofSeconds(10));

        assertThat(answer.status()).isEqualTo(431);
        assertThat(answer.body()).doesNotContain("\"error\"");
    }

    @Test
    void headersJustUnder16KbPass() {
        Answer answer = HttpClient.create().headers(h -> h.set("X-Padding", "a".repeat(15 * 1024)))
                .get().uri("http://127.0.0.1:" + port + "/api/v2/appointment/public/x")
                .responseSingle((response, content) -> content.asString().defaultIfEmpty("")
                        .map(text -> new Answer(response.status().code(), text, copy(response.responseHeaders()))))
                .block(Duration.ofSeconds(10));

        assertThat(answer.status()).isEqualTo(200);
    }

    @Test
    void uriOver8KbIs414Plain() {
        Answer answer = HttpClient.create().get()
                .uri("http://127.0.0.1:" + port + "/api/v2/appointment/public/" + "a".repeat(9 * 1024))
                .responseSingle((response, content) -> content.asString().defaultIfEmpty("")
                        .map(text -> new Answer(response.status().code(), text, copy(response.responseHeaders()))))
                .block(Duration.ofSeconds(10));

        assertThat(answer.status()).isEqualTo(414);
        assertThat(answer.body()).doesNotContain("\"error\"");
    }
}

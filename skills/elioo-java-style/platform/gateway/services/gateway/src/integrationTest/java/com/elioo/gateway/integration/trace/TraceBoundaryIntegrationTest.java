package com.elioo.gateway.integration.trace;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;

/** What the trace is, whatever the client sends: always one this gateway started. */
class TraceBoundaryIntegrationTest extends AbstractGatewayIntegrationTest {

    private static final String CLIENT_TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String PATH = "/api/v2/appointment/patient/x";
    private static final String PUBLIC_PATH = "/api/v2/appointment/public/x";

    @LocalServerPort
    private int port;

    private String bearer;

    @BeforeEach
    void reset() {
        resetServers();
        bearer = "Bearer " + activeToken("u1");
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private LoggedRequest received() {
        List<LoggedRequest> requests = appointment.findAll(anyRequestedFor(anyUrl()));
        assertThat(requests).hasSize(1);
        return requests.get(0);
    }

    @Test
    void outsideTraceparentNeverReachesTheTrace() {
        EntityExchangeResult<byte[]> result = client.get().uri(uri(PATH)).header(HttpHeaders.AUTHORIZATION, bearer)
                .header("traceparent", "00-" + CLIENT_TRACE + "-00f067aa0ba902b7-01")
                .header("tracestate", "a=b")
                .exchange().expectStatus().isOk()
                .expectBody().returnResult();

        String traceId = result.getResponseHeaders().getFirst("Trace-Id");
        assertThat(traceId).matches("[0-9a-f]{32}").isNotEqualTo(CLIENT_TRACE);
        String downstream = received().getHeaders().getHeader("traceparent").firstValue();
        assertThat(downstream).startsWith("00-" + traceId + "-").matches(".*-[0-9a-f]{2}$");
        int flags = Integer.parseInt(downstream.substring(downstream.length() - 2), 16);
        assertThat(flags & 1).as("sampled").isEqualTo(1);
        assertThat(received().getHeaders().getHeader("tracestate").isPresent()).isFalse();
    }

    @Test
    void everyRequestStartsANewTrace() {
        String first = client.get().uri(uri(PATH)).header(HttpHeaders.AUTHORIZATION, bearer).exchange().expectStatus().isOk()
                .returnResult(String.class).getResponseHeaders().getFirst("Trace-Id");
        String second = client.get().uri(uri(PATH)).header(HttpHeaders.AUTHORIZATION, bearer).exchange().expectStatus().isOk()
                .returnResult(String.class).getResponseHeaders().getFirst("Trace-Id");

        assertThat(first).matches("[0-9a-f]{32}");
        assertThat(second).matches("[0-9a-f]{32}").isNotEqualTo(first);
    }

    @Test
    void outsideBaggageNeverReachesAService() {
        client.get().uri(uri(PUBLIC_PATH)).header("baggage", "userId=evil,other=x").exchange().expectStatus().isOk();

        assertThat(received().getHeaders().getHeader("baggage").isPresent()).isFalse();
    }

    @Test
    void outsideBaggageIsReplacedByTheVerifiedSubject() {
        client.get().uri(uri(PATH)).header(HttpHeaders.AUTHORIZATION, bearer).header("baggage", "userId=evil,other=x")
                .exchange().expectStatus().isOk();

        assertThat(received().getHeaders().getHeader("baggage").values()).containsExactly("userId=u1");
    }

    /** Percent-encoded as the services' W3C baggage decoder reads it: a space is %20, never the form encoding's +. */
    @Test
    void aSubjectWithASpaceIsPercentEncoded() {
        client.get().uri(uri(PATH)).header(HttpHeaders.AUTHORIZATION, "Bearer " + activeToken("a b")).exchange()
                .expectStatus().isOk();

        assertThat(received().getHeaders().getHeader("baggage").values()).containsExactly("userId=a%20b");
    }

    @Test
    void refusalRequestIdIsTheTraceId() {
        EntityExchangeResult<byte[]> result = client.get().uri(uri("/nothing/here"))
                .exchange().expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.meta.requestId").value(id -> assertThat(id).asString().matches("[0-9a-f]{32}"))
                .returnResult();

        String traceId = result.getResponseHeaders().getFirst("Trace-Id");
        assertThat(new String(result.getResponseBody())).contains("\"requestId\":\"" + traceId + "\"");
    }
}

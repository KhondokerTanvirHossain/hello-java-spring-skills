package com.elioo.gateway.integration.resilience;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

/**
 * Breakers, timeouts and the time limiter through the real filter chain. The shape is small (window 4,
 * judged after 4, open 2 s); appointment answers within 300 ms, its reports route within 300 ms too, and
 * {@code lab} keeps the 10 s default. All paths are public: the token check is not what is tested.
 */
class ResilienceIntegrationTest extends AbstractGatewayIntegrationTest {

    private static final String APPOINTMENT = "/api/v2/appointment/public/x";
    private static final String SLOW_KEY = "appointment:GET /api/v2/appointment/admin/reports/**";
    /** Bound to loopback, never listening: the upstream that is down. A connection to it is refused. */
    private static Socket ghost;

    @Autowired
    private CircuitBreakerRegistry registry;

    @DynamicPropertySource
    static void shape(DynamicPropertyRegistry r) {
        r.add("elioo.gateway.breaker.window", () -> "4");
        r.add("elioo.gateway.breaker.minimum-calls", () -> "4");
        r.add("elioo.gateway.breaker.open", () -> "2s");
        r.add("elioo.gateway.services.appointment.response-timeout", () -> "300ms");
        r.add("elioo.gateway.services.appointment.slow-routes[GET /api/v2/appointment/admin/reports/**]", () -> "300ms");
        r.add("elioo.gateway.services.appointment.slow-routes[GET /api/v2/appointment/public/download/**]", () -> "2s");
        r.add("elioo.gateway.services.lab.uri", appointment::baseUrl);
        r.add("elioo.gateway.services.ghost.uri", () -> "http://127.0.0.1:" + ghost.getLocalPort());
    }

    /** Held for the whole class: no other listener can take the port between picking it and using it. */
    @BeforeAll
    static void holdGhostPort() throws IOException {
        ghost = new Socket();
        ghost.bind(new InetSocketAddress("127.0.0.1", 0));
    }

    @AfterAll
    static void releaseGhostPort() throws IOException {
        ghost.close();
    }

    @BeforeEach
    void reset() {
        resetServers();
        bearer = "Bearer " + activeToken("u1");
        registry.getAllCircuitBreakers().forEach(CircuitBreaker::reset);
    }

    private String bearer;

    /** Public paths need no token; the others carry the one {@link #reset()} stubbed. */
    private WebTestClient.ResponseSpec get(String path) {
        WebTestClient.RequestHeadersSpec<?> request = client.get().uri(path);
        return (path.contains("/public/") ? request : request.header(HttpHeaders.AUTHORIZATION, bearer)).exchange();
    }

    private void stubDelay(int status, int delayMs) {
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(status).withFixedDelay(delayMs).withBody("svc-body")));
    }

    private void drive(String path, int calls) {
        for (int i = 0; i < calls; i++) {
            get(path).returnResult(String.class);
        }
    }

    private CircuitBreaker breaker(String name) {
        return registry.circuitBreaker(name);
    }

    @Test
    void opensOnTimeouts() {
        stubDelay(200, 1000);
        for (int i = 0; i < 4; i++) {
            get(APPOINTMENT).expectStatus().isEqualTo(504).expectBody().jsonPath("$.error.code").isEqualTo("UPSTREAM_TIMEOUT");
        }
        assertThat(breaker("appointment").getState()).isEqualTo(CircuitBreaker.State.OPEN);
        appointment.resetRequests();

        get(APPOINTMENT).expectStatus().isEqualTo(503).expectHeader().valueEquals("Retry-After", "2")
                .expectBody().jsonPath("$.error.code").isEqualTo("SERVICE_UNAVAILABLE");
        assertThat(appointment.findAll(anyRequestedFor(anyUrl()))).isEmpty();
    }

    /**
     * A route timeout is a failure, not a slow success. Two fast answers then two timeouts are 50 % failures
     * (the failure rule opens at 50 %) but only 50 % slow calls (the slow rule needs 80 %), so only the
     * failure rule can open the breaker here; {@link #opensOnTimeouts()} cannot tell the two rules apart.
     */
    @Test
    void opensOnTimeoutFailureRateBelowSlowRate() {
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
        drive(APPOINTMENT, 2);
        stubDelay(200, 1000);
        for (int i = 0; i < 2; i++) {
            get(APPOINTMENT).expectStatus().isEqualTo(504).expectBody().jsonPath("$.error.code").isEqualTo("UPSTREAM_TIMEOUT");
        }
        assertThat(breaker("appointment").getMetrics().getNumberOfFailedCalls()).isEqualTo(2);
        assertThat(breaker("appointment").getState()).isEqualTo(CircuitBreaker.State.OPEN);
    }

    @Test
    void opensOn502And504PassingThemThrough() {
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(502).withBody("their-502")));
        get(APPOINTMENT).expectStatus().isEqualTo(502).expectBody(String.class).isEqualTo("their-502");
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(504).withBody("their-504")));
        get(APPOINTMENT).expectStatus().isEqualTo(504).expectBody(String.class).isEqualTo("their-504");
        drive(APPOINTMENT, 2);

        assertThat(breaker("appointment").getState()).isEqualTo(CircuitBreaker.State.OPEN);
        get(APPOINTMENT).expectStatus().isEqualTo(503);
    }

    @Test
    void staysClosedOn500And503And4xx() {
        int[] statuses = {500, 503, 400, 404, 409, 422, 429, 401};
        for (int i = 0; i < 40; i++) {
            int status = statuses[i % statuses.length];
            appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(status).withBody("own-" + status)));
            get(APPOINTMENT).expectStatus().isEqualTo(status).expectBody(String.class).isEqualTo("own-" + status);
        }
        assertThat(breaker("appointment").getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void connectFailureIs502Unreachable() {
        get("/api/v2/ghost/public/x").expectStatus().isEqualTo(502)
                .expectBody().jsonPath("$.error.code").isEqualTo("UPSTREAM_UNREACHABLE");
    }

    @Test
    void connectFailuresOpenThatServicesBreakerOnly() {
        drive("/api/v2/ghost/public/x", 4);
        assertThat(breaker("ghost").getState()).isEqualTo(CircuitBreaker.State.OPEN);
        get("/api/v2/ghost/public/x").expectStatus().isEqualTo(503);
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200)));
        get(APPOINTMENT).expectStatus().isOk();
    }

    @Test
    void postToAClosedPortIsOneAttempt502() {
        client.post().uri("/api/v2/ghost/public/x").bodyValue("{}").exchange().expectStatus().isEqualTo(502)
                .expectBody().jsonPath("$.error.code").isEqualTo("UPSTREAM_UNREACHABLE");
        assertThat(breaker("ghost").getMetrics().getNumberOfFailedCalls()).isEqualTo(1);
    }

    @Test
    void getOnAClosedPortIsOneBreakerCallEvenAfterItsRetry() {
        get("/api/v2/ghost/public/x").expectStatus().isEqualTo(502);
        assertThat(breaker("ghost").getMetrics().getNumberOfFailedCalls()).isEqualTo(1);
    }

    @Test
    void getNotRetriedOnTimeout() {
        stubDelay(200, 1000);
        get(APPOINTMENT).expectStatus().isEqualTo(504);
        assertThat(appointment.findAll(anyRequestedFor(anyUrl()))).hasSize(1);
    }

    @Test
    void closesAfterTrialCalls() throws InterruptedException {
        stubDelay(200, 1000);
        drive(APPOINTMENT, 4);
        assertThat(breaker("appointment").getState()).isEqualTo(CircuitBreaker.State.OPEN);

        Thread.sleep(Duration.ofMillis(2200));
        appointment.resetAll();
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
        for (int i = 0; i < 5; i++) {
            get(APPOINTMENT).expectStatus().isOk();
        }
        assertThat(breaker("appointment").getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void slowRouteHasOwnBreaker() {
        stubDelay(200, 1000);
        drive("/api/v2/appointment/admin/reports/monthly", 4);

        assertThat(breaker(SLOW_KEY).getState()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(breaker("appointment").getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200)));
        get(APPOINTMENT).expectStatus().isOk();
        get("/api/v2/appointment/admin/reports/monthly").expectStatus().isEqualTo(503);
    }

    @Test
    void slowRouteOnAVersionedPathHasItsOwnBreakerAndTheVersionsDeployment() {
        healthRecord.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withFixedDelay(1000)));
        // /api/v1/.../reports/** is a slow route (30 s, so no timeout here): the version's deployment answers
        // after 1 s, which is not slow against 30 s; its breaker stays its own.
        get("/api/v1/appointment/admin/reports/monthly").expectStatus().isOk();
        assertThat(breaker("appointment:GET /api/v1/appointment/admin/reports/**").getMetrics().getNumberOfSuccessfulCalls())
                .isEqualTo(1);
        assertThat(breaker("appointment").getMetrics().getNumberOfBufferedCalls()).isZero();
        assertThat(breaker("appointment-v1").getMetrics().getNumberOfBufferedCalls()).isZero();
    }

    @Test
    void versionDeploymentHasOwnBreaker() {
        healthRecord.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(504).withBody("v1-504")));
        drive("/api/v1/appointment/public/x", 4);

        assertThat(breaker("appointment-v1").getState()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(breaker("appointment").getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200)));
        get(APPOINTMENT).expectStatus().isOk();
        get("/api/v1/appointment/public/x").expectStatus().isEqualTo(503);
    }

    @Test
    void otherServicesUnaffected() {
        stubDelay(200, 1000);
        drive(APPOINTMENT, 4);
        assertThat(breaker("appointment").getState()).isEqualTo(CircuitBreaker.State.OPEN);

        appointment.resetAll();
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("lab-ok")));
        get("/api/v2/lab/public/x").expectStatus().isOk().expectBody(String.class).isEqualTo("lab-ok");
    }

    @Test
    void timeLimiterDoesNotCutA10sRouteAt1s() {
        stubDelay(200, 3000);
        get("/api/v2/lab/public/x").expectStatus().isOk().expectBody(String.class).isEqualTo("svc-body");
        assertThat(breaker("lab").getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void slowBodyAfterFastHeadersIsNotCut() {
        String body = "0123456789".repeat(40);
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody(body)
                .withChunkedDribbleDelay(4, 4000)));

        client.mutate().responseTimeout(Duration.ofSeconds(15)).build().get().uri("/api/v2/appointment/public/download/file")
                .exchange().expectStatus().isEqualTo(HttpStatus.OK).expectBody(String.class).isEqualTo(body);
        assertThat(breaker("appointment:GET /api/v2/appointment/public/download/**").getState())
                .isEqualTo(CircuitBreaker.State.CLOSED);
    }
}

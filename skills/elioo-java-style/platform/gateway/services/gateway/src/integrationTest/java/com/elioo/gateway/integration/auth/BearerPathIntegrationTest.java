package com.elioo.gateway.integration.auth;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.reactive.server.WebTestClient;

import com.elioo.gateway.auth.GuardedTokenCheck;
import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;
import com.elioo.gateway.support.FakeKeycloak;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * The bearer path on the real chains: every request on a route that needs a token is introspected,
 * and only an active verdict reaches the service, with the same token and {@code baggage: userId=<sub>}.
 * Trouble at the auth server is 503, never 401. Also the chain choice itself: a request that carries
 * a {@code SESSION} cookie takes the session chain, whatever else it carries.
 */
@ExtendWith(OutputCaptureExtension.class)
class BearerPathIntegrationTest extends AbstractGatewayIntegrationTest {

    private static final String PATH = "/api/v2/appointment/patient/x";
    private static final String PUBLIC_PATH = "/api/v2/appointment/public/x";

    @LocalServerPort
    private int port;

    @Autowired
    private CircuitBreakerRegistry breakers;

    @Autowired
    private MeterRegistry meters;

    @BeforeEach
    void reset() {
        resetServers();
        breakers.circuitBreaker(GuardedTokenCheck.BREAKER_NAME).reset();
        fakeKeycloak.publishKeys();
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
    }

    /** Called on 127.0.0.1, so the address the gateway sees for the client is known. */
    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private static List<LoggedRequest> serviceCalls() {
        return appointment.findAll(anyRequestedFor(anyUrl()));
    }

    private static int introspections() {
        return keycloak.findAll(postRequestedFor(urlEqualTo(FakeKeycloak.INTROSPECT_PATH))).size();
    }

    private double tokenChecks() {
        return meters.find("gateway.tokencheck").counters().stream().mapToDouble(Counter::count).sum();
    }

    private static void introspectionAnswers(int status, String body) {
        keycloak.stubFor(post(urlEqualTo(FakeKeycloak.INTROSPECT_PATH)).willReturn(aResponse().withStatus(status)
                .withHeader("Content-Type", "application/json").withBody(body)));
    }

    private void expectUnavailable(String token) {
        client.get().uri(uri(PATH)).header(HttpHeaders.AUTHORIZATION, "Bearer " + token).exchange()
                .expectStatus().isEqualTo(503)
                .expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "10")
                .expectBody().jsonPath("$.error.code").isEqualTo("DOWNSTREAM_UNAVAILABLE");
        assertThat(serviceCalls()).isEmpty();
    }

    private WebTestClient.ResponseSpec expectAuthRequired(WebTestClient.ResponseSpec response) {
        response.expectStatus().isUnauthorized()
                .expectHeader().doesNotExist(HttpHeaders.LOCATION)
                .expectHeader().doesNotExist(HttpHeaders.WWW_AUTHENTICATE)
                .expectBody().jsonPath("$.error.code").isEqualTo("AUTH_REQUIRED");
        return response;
    }

    @Test
    void activeTokenIsRelayed() {
        String token = activeToken("u1");

        client.get().uri(uri(PATH)).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .header("baggage", "userId=evil").header("x-identity", "evil").header("x-roles", "admin")
                .exchange().expectStatus().isOk();

        assertThat(serviceCalls()).hasSize(1);
        var received = serviceCalls().get(0).getHeaders();
        assertThat(received.getHeader(HttpHeaders.AUTHORIZATION).values()).containsExactly("Bearer " + token);
        assertThat(received.getHeader("baggage").values()).containsExactly("userId=u1");
        assertThat(received.getHeader("x-identity").isPresent()).isFalse();
        assertThat(received.getHeader("x-roles").isPresent()).isFalse();
    }

    @Test
    void inactiveIs401WithoutDownstreamCall() {
        String token = fakeKeycloak.signAccessToken("u1");
        introspectionAnswers(200, "{\"active\":false}");

        expectAuthRequired(client.get().uri(uri(PATH)).header(HttpHeaders.AUTHORIZATION, "Bearer " + token).exchange());

        assertThat(introspections()).isEqualTo(1);
        assertThat(serviceCalls()).isEmpty();
    }

    @Test
    void introspection401Is503NotA401() {
        String token = fakeKeycloak.signAccessToken("u1");
        introspectionAnswers(401, "{\"error\":\"invalid_client\"}");

        expectUnavailable(token);
    }

    @Test
    void introspection500Is503() {
        String token = fakeKeycloak.signAccessToken("u1");
        introspectionAnswers(500, "{}");

        expectUnavailable(token);
    }

    @Test
    void introspectionTimeoutIs503() {
        String token = fakeKeycloak.signAccessToken("u1");
        keycloak.stubFor(post(urlEqualTo(FakeKeycloak.INTROSPECT_PATH)).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody("{\"active\":true,\"sub\":\"u1\"}")
                .withFixedDelay(1500)));

        expectUnavailable(token);
    }

    @Test
    void missingTokenIs401() {
        expectAuthRequired(client.get().uri(uri(PATH)).exchange());

        assertThat(introspections()).isZero();
        assertThat(serviceCalls()).isEmpty();
    }

    @Test
    void basicAuthIs401() {
        expectAuthRequired(client.get().uri(uri(PATH)).header(HttpHeaders.AUTHORIZATION, "Basic dXNlcjpwYXNz")
                .exchange());

        assertThat(introspections()).isZero();
        assertThat(serviceCalls()).isEmpty();
    }

    @Test
    void blankOrMalformedBearerIs401BeforeAnyTokenCheck() {
        double before = tokenChecks();

        for (String value : new String[] {"Bearer", "Bearer ", "bearer  ", "Bearer a b", "Bearer \"x\""}) {
            expectAuthRequired(client.get().uri(uri(PATH)).header(HttpHeaders.AUTHORIZATION, value).exchange());
        }
        expectAuthRequired(client.get().uri(uri(PATH)).header(HttpHeaders.AUTHORIZATION, "Bearer a", "Bearer b")
                .exchange());

        assertThat(tokenChecks()).as("no token check ran").isEqualTo(before);
        assertThat(introspections()).isZero();
        assertThat(serviceCalls()).isEmpty();
    }

    @Test
    void publicRouteNeedsNoTokenAndGetsNoAuthorization() {
        String token = fakeKeycloak.signAccessToken("u1");

        client.get().uri(uri(PUBLIC_PATH)).header(HttpHeaders.AUTHORIZATION, "Bearer " + token).exchange()
                .expectStatus().isOk();
        client.get().uri(uri(PUBLIC_PATH)).exchange().expectStatus().isOk();

        assertThat(serviceCalls()).hasSize(2)
                .allSatisfy(call -> {
                    assertThat(call.getHeaders().getHeader(HttpHeaders.AUTHORIZATION).isPresent()).isFalse();
                    assertThat(call.getHeaders().getHeader("baggage").isPresent()).isFalse();
                });
        assertThat(introspections()).isZero();
    }

    @Test
    void everyRequestIntrospected() {
        String token = activeToken("u1");

        for (int i = 0; i < 3; i++) {
            client.get().uri(uri(PATH)).header(HttpHeaders.AUTHORIZATION, "Bearer " + token).exchange()
                    .expectStatus().isOk();
        }

        assertThat(introspections()).isEqualTo(3);
        assertThat(serviceCalls()).hasSize(3);
    }

    @Test
    void userIdOnAccessLine(CapturedOutput output) {
        String token = activeToken("u-line-1");

        client.get().uri(uri(PATH)).header(HttpHeaders.AUTHORIZATION, "Bearer " + token).exchange()
                .expectStatus().isOk();

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(accessLines(output)).hasSize(1));
        assertThat(accessLines(output).get(0)).contains("\"userId\":\"u-line-1\"");
        assertThat(output.getAll()).doesNotContain(token);
    }

    @Test
    void unknownRouteIs404Not401() {
        client.get().uri(uri("/api/v2/billing/patient/x")).exchange()
                .expectStatus().isNotFound()
                .expectBody().jsonPath("$.error.code").isEqualTo("HTTP_404");

        assertThat(introspections()).isZero();
    }

    @Test
    void noGeneratedLoginPage() {
        client.get().uri(uri("/login")).exchange()
                .expectStatus().isNotFound()
                .expectHeader().doesNotExist(HttpHeaders.LOCATION)
                .expectBody().jsonPath("$.error.code").isEqualTo("HTTP_404");
    }

    @Test
    void sessionCookieWithBearerTakesTheSessionChainAndTheBearerIsNeverChecked() {
        String token = activeToken("u1");

        expectAuthRequired(client.get().uri(uri(PATH)).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .cookie("SESSION", "s1").exchange());

        assertThat(introspections()).isZero();
        assertThat(serviceCalls()).isEmpty();
    }

    @Test
    void unsafeMethodWithSessionCookieAndNoCsrfTokenIs403() {
        client.post().uri(uri(PUBLIC_PATH)).cookie("SESSION", "s1").exchange()
                .expectStatus().isForbidden()
                .expectBody().jsonPath("$.error.code").isEqualTo("AUTH_FORBIDDEN");

        assertThat(serviceCalls()).isEmpty();
    }

    @Test
    void anonymousPostToPublicRouteIsNotCsrfRefused() {
        client.post().uri(uri(PUBLIC_PATH)).bodyValue("{}").exchange().expectStatus().isOk();
        client.post().uri(uri(PUBLIC_PATH)).header(HttpHeaders.AUTHORIZATION, "Bearer " + activeToken("u1"))
                .bodyValue("{}").exchange().expectStatus().isOk();

        assertThat(serviceCalls()).hasSize(2);
    }

    @Test
    void bearerPostNeedsNoCsrfToken() {
        String token = activeToken("u1");

        client.post().uri(uri(PATH)).header(HttpHeaders.AUTHORIZATION, "Bearer " + token).bodyValue("{}")
                .exchange().expectStatus().isOk();

        assertThat(serviceCalls()).hasSize(1);
    }

    private static List<String> accessLines(CapturedOutput output) {
        return Arrays.stream(output.getAll().split("\n")).filter(line -> line.contains("\"message\":\"access ")).toList();
    }
}
